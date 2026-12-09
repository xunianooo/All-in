package com.gaeul.allin;

import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Caller serializes this complete transaction against engine lifecycle operations.
 *
 * <p>A damaged (unparseable) durable configuration cannot be sealed into the v1 rollback
 * envelope, so {@link #apply} accepts a null rollback ciphertext. In that case no snapshot is
 * staged or published and the caller is responsible for the rescue copy that holds the exact
 * pre-restore bytes; an older snapshot is left untouched rather than overwritten, and
 * {@link #STALE_MARKER} records that it now predates the current configuration.
 *
 * <p>The staged snapshot is only deleted once the pre-restore configuration is known to be back
 * on disk, or once an identical copy of it has been verified under the content-addressed salvage
 * name. If the rollback itself fails, that ciphertext is the only remaining copy of the previous
 * configuration, so it is published under that name and only the staged duplicate is removed
 * afterwards; when the name already holds different content, or the copy cannot be verified, the
 * staged file itself is kept instead of being removed.
 */
final class BackupRestoreTransaction {
    interface Engine {
        byte[] readCurrent() throws Exception;
        void retireAndStop() throws Exception;
        void restart() throws Exception;
    }
    interface Fault { void at(String stage) throws Exception; }
    interface ProtectionMerge { void merge() throws Exception; }
    private final File config, snapshot;
    private final Engine engine;
    private final Fault fault;
    BackupRestoreTransaction(File config, File snapshot, Engine engine, Fault fault) {
        this.config = config; this.snapshot = snapshot; this.engine = engine; this.fault = fault;
    }
    void apply(byte[] expectedHash, byte[] replacement, byte[] rollbackCiphertext) throws Exception {
        apply(expectedHash, replacement, rollbackCiphertext, null);
    }
    void apply(byte[] expectedHash, byte[] replacement, byte[] rollbackCiphertext, ProtectionMerge protectionMerge) throws Exception {
        byte[] original = null, disk = null;
        boolean retired = false, replaced = false, committing = false;
        // Set when the rollback could not write the previous configuration back, so the staged
        // snapshot holds its only remaining copy and must never be deleted.
        boolean lastCopy = false;
        File staged = null;
        String salvage = null;
        File marker = stateFile(config, RESTORE_PENDING);
        try {
            if (marker.exists()) throw new IOException("An earlier backup restore still requires recovery");
            EncryptedConfigBackup.validateConfig(replacement);
            original = engine.readCurrent();
            compare(expectedHash, original);
            EncryptedConfigBackup.checkInterrupted();
            retired = true; // retireAndStop may partially succeed
            engine.retireAndStop();
            fault.at("stopped");
            disk = BackupFiles.readFile(config, EncryptedConfigBackup.MAX_CONFIG_BYTES);
            compare(expectedHash, disk);
            EncryptedConfigBackup.checkInterrupted();
            // A damaged pre-restore configuration has no rollback snapshot to publish, so an
            // older snapshot is left byte-identical instead of being overwritten with an
            // unrelated rollback state. The rescue copy holds the pre-restore bytes.
            if (rollbackCiphertext != null) {
                staged = stateFile(config, ROLLBACK_PENDING);
                // No restore can have installed a new configuration without its journal.
                BackupFiles.atomicWrite(staged, rollbackCiphertext);
                salvage = salvageNameFor(rollbackCiphertext);
            }
            Pending journal = new Pending(false, hex(expectedHash), digest(replacement),
                    rollbackCiphertext == null ? "" : digest(rollbackCiphertext));
            writePending(marker, journal);
            fault.at("snapshot");
            EncryptedConfigBackup.checkInterrupted();
            if (protectionMerge != null) {
                protectionMerge.merge();
                fault.at("protectionMerged");
                EncryptedConfigBackup.checkInterrupted();
            }
            File candidate = BackupFiles.stage(config, replacement);
            try {
                BackupFiles.replace(candidate, config);
                replaced = true;
                BackupFiles.syncParent(config);
            } finally {
                if (candidate.exists()) candidate.delete();
            }
            fault.at("replaced");
            EncryptedConfigBackup.checkInterrupted();
            // Startup may migrate config.json. Record that the exact replacement was installed
            // while the listener is still stopped, before its bytes can legitimately change.
            journal = new Pending(true, journal.before, journal.after, journal.rollback);
            writePending(marker, journal);
            engine.restart();
            fault.at("restarted");
            EncryptedConfigBackup.checkInterrupted();
            if (staged != null) fault.at("commitSnapshot");
            committing = true;
            finishInstalled(config, snapshot, journal, fault);
            staged = null;
        } catch (Exception failure) {
            // Once publication begins, the journal can finish it without rolling back a live
            // configuration or mistakenly discarding the only copy after a successful rename.
            if (committing) throw failure;
            // Rollback I/O must run even if cancellation interrupted the worker.
            boolean interrupted = Thread.interrupted();
            String kept = null;
            if (retired) {
                Exception rollbackFailure = null;
                boolean stopped = false, restored = !replaced;
                try { engine.retireAndStop(); stopped = true; }
                catch (Exception e) { rollbackFailure = e; }
                // Retire must precede stop; a failed stop still blocks old writers.
                if (replaced) try { BackupFiles.atomicWrite(config, original); restored = true; }
                catch (Exception e) { if (rollbackFailure == null) rollbackFailure = e; else rollbackFailure.addSuppressed(e); }
                if (replaced && !restored && staged != null) {
                    // The previous configuration now exists only inside the staged snapshot.
                    // Publish it under its content-addressed name; if that is impossible keep
                    // the staged file itself. Deleting it would destroy the only surviving copy.
                    lastCopy = true;
                    File published = keepStagedSnapshot(staged, salvage, rollbackFailure);
                    if (published != null) { staged = null; kept = published.getName(); }
                    else kept = staged.getName();
                }
                if (restored) {
                    try {
                        BackupFiles.removeDurably(marker);
                        if (staged != null) BackupFiles.removeDurably(staged);
                    } catch (Exception e) {
                        if (rollbackFailure == null) rollbackFailure = e;
                        else rollbackFailure.addSuppressed(e);
                    }
                }
                if (stopped && restored) try { engine.restart(); }
                catch (Exception e) { if (rollbackFailure == null) rollbackFailure = e; else rollbackFailure.addSuppressed(e); }
                if (rollbackFailure != null) {
                    failure.addSuppressed(rollbackFailure);
                    if (interrupted) Thread.currentThread().interrupt();
                    // The name is derived from a content hash, never from the configuration.
                    throw new IllegalStateException("restore and rollback failed"
                            + (kept == null ? "" : "; pre-restore snapshot kept as " + kept), failure);
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            throw failure;
        } finally {
            if (staged != null && !lastCopy && !marker.exists()) staged.delete();
            EncryptedConfigBackup.clear(original); EncryptedConfigBackup.clear(disk);
        }
    }
    private static final String RESTORE_PENDING = "config-restore.pending";
    private static final String ROLLBACK_PENDING = "backup-restore-pending.tmp";
    private static final Fault NO_FAULT = stage -> { };

    private static final class Pending {
        final boolean installed;
        final String before, after, rollback;

        Pending(boolean installed, String before, String after, String rollback) {
            this.installed = installed;
            this.before = before;
            this.after = after;
            this.rollback = rollback;
        }
    }

    private static File stateFile(File config, String name) {
        return new File(config.getAbsoluteFile().getParentFile(), name);
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            int octet = value & 255;
            out.append(Character.forDigit(octet >>> 4, 16));
            out.append(Character.forDigit(octet & 15, 16));
        }
        return out.toString();
    }

    private static String digest(byte[] bytes) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        try { return hex(hash); }
        finally { EncryptedConfigBackup.clear(hash); }
    }

    private static boolean matchesDigest(File file, String expected, int limit) throws Exception {
        if (!file.isFile()) return false;
        byte[] bytes = BackupFiles.readFile(file, limit);
        try { return expected.equals(digest(bytes)); }
        finally { EncryptedConfigBackup.clear(bytes); }
    }

    private static void writePending(File marker, Pending pending) throws IOException {
        String state = (pending.installed ? "installed" : "prepared") + "\n"
                + pending.before + "\n" + pending.after + "\n" + pending.rollback + "\n";
        BackupFiles.atomicWrite(marker, state.getBytes(StandardCharsets.US_ASCII));
    }

    private static Pending readPending(File marker) throws IOException {
        byte[] bytes = BackupFiles.readFile(marker, 256);
        String[] fields = new String(bytes, StandardCharsets.US_ASCII).split("\\n", -1);
        if (fields.length != 5 || !fields[4].isEmpty()
                || !("prepared".equals(fields[0]) || "installed".equals(fields[0]))
                || !fields[1].matches("[0-9a-f]{64}") || !fields[2].matches("[0-9a-f]{64}")
                || !(fields[3].isEmpty() || fields[3].matches("[0-9a-f]{64}")))
            throw new IOException("Invalid backup restore state");
        return new Pending("installed".equals(fields[0]), fields[1], fields[2], fields[3]);
    }

    /** Run before opening the gateway or accessing a stopped gateway's configuration. */
    static void recoverPending(File config, File snapshot) throws Exception {
        File marker = stateFile(config, RESTORE_PENDING);
        if (!marker.exists()) return;
        Pending pending = readPending(marker);
        byte[] current = BackupFiles.readFile(config, EncryptedConfigBackup.MAX_CONFIG_BYTES);
        try {
            String actual = digest(current);
            if (!actual.equals(pending.after) && actual.equals(pending.before)) {
                BackupFiles.removeDurably(stateFile(config, ROLLBACK_PENDING));
                BackupFiles.removeDurably(marker);
                return;
            }
            if (!pending.installed && !actual.equals(pending.after))
                throw new IOException("Configuration does not match interrupted backup restore");
            EncryptedConfigBackup.validateConfig(current);
            finishInstalled(config, snapshot, pending, NO_FAULT);
        } finally { EncryptedConfigBackup.clear(current); }
    }

    private static void finishInstalled(File config, File snapshot, Pending pending, Fault fault) throws Exception {
        File staged = stateFile(config, ROLLBACK_PENDING);
        File stale = new File(snapshot.getAbsoluteFile().getParentFile(), STALE_MARKER);
        if (!pending.rollback.isEmpty()) {
            int limit = EncryptedConfigBackup.MAX_BACKUP_BYTES;
            if (staged.exists()) {
                if (!matchesDigest(staged, pending.rollback, limit))
                    throw new IOException("Invalid pending rollback snapshot");
                BackupFiles.replace(staged, snapshot);
                fault.at("snapshotPublished");
            } else if (!matchesDigest(snapshot, pending.rollback, limit)) {
                File salvage = stateFile(config, "config-rollback-" + pending.rollback.substring(0, 16) + ".aibk");
                if (!matchesDigest(salvage, pending.rollback, limit))
                    throw new IOException("Pending rollback snapshot is missing");
                // Copy rather than consume the independently addressable rescue artifact.
                byte[] bytes = BackupFiles.readFile(salvage, limit);
                try { BackupFiles.atomicWrite(snapshot, bytes); }
                finally { EncryptedConfigBackup.clear(bytes); }
            }
            BackupFiles.syncParent(snapshot);
            BackupFiles.removeDurably(stale);
        } else if (snapshot.isFile()) {
            BackupFiles.atomicWrite(stale, STALE_MARKER_BYTES);
        }
        BackupFiles.removeDurably(stateFile(config, RESTORE_PENDING));
    }

    private static void compare(byte[] expected, byte[] data) throws Exception {
        byte[] actual = MessageDigest.getInstance("SHA-256").digest(data);
        try { if (expected == null || !MessageDigest.isEqual(expected, actual)) throw new IllegalStateException("configuration changed"); }
        finally { EncryptedConfigBackup.clear(actual); }
    }

    /** Marker telling the UI that the rollback snapshot predates a damaged-configuration restore. */
    static final String STALE_MARKER = "config-rollback.stale";
    private static final byte[] STALE_MARKER_BYTES =
            "a damaged configuration was restored without a rollback snapshot\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    /**
     * Content-addressed name for a pre-restore snapshot that had to be kept because the rollback
     * could not restore the previous configuration.
     */
    static String salvageNameFor(byte[] ciphertext) {
        if (ciphertext == null || ciphertext.length == 0) return null;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(ciphertext);
            try {
                StringBuilder hex = new StringBuilder();
                for (int i = 0; i < 8; i++) hex.append(String.format(java.util.Locale.ROOT, "%02x", digest[i] & 255));
                return "config-rollback-" + hex + ".aibk";
            } finally { EncryptedConfigBackup.clear(digest); }
        } catch (Exception unavailableDigest) { return null; }
    }

    /**
     * Keep the staged snapshot under its content-addressed salvage name without ever replacing
     * different content. Returns the file that holds the copy, or null when the caller must keep
     * the staged file itself (a conflict, an unverifiable target or a failed publish).
     */
    private static File keepStagedSnapshot(File staged, String salvageName, Exception rollbackFailure) {
        File target = null;
        try {
            File directory = staged.getAbsoluteFile().getParentFile();
            if (directory == null || salvageName == null) return null;
            target = new File(directory, salvageName);
            if (target.exists()) {
                // Content addressed: only an identical copy is reused, anything else is a conflict.
                if (!sameBytes(target, staged)) return null;
                // The verified copy under the durable name now holds these bytes, so the staged
                // duplicate is pure residue. Remove it, but only trust the target once the
                // duplicate is really gone; otherwise the caller keeps the staged file.
                return discardStaged(staged) ? target : null;
            }
            BackupFiles.replace(staged, target);
            BackupFiles.syncParent(target);
            return target.isFile() && !staged.exists() ? target : null;
        } catch (Exception publishFailure) {
            if (rollbackFailure != null) rollbackFailure.addSuppressed(publishFailure);
            // A move that failed after the rename still left the copy under its name.
            try { if (target != null && !staged.exists() && target.isFile()) return target; }
            catch (RuntimeException ignored) { }
            return null;
        }
    }

    /**
     * Delete a staged duplicate whose bytes are already verified in the durable copy, and report
     * whether it is verifiably gone. Anything unverifiable keeps the caller on the safe path.
     */
    private static boolean discardStaged(File staged) {
        try {
            if (!staged.delete() && staged.exists()) return false;
            // Only real absence counts: a path recreated by another writer is not a cleanup.
            return !staged.exists();
        } catch (SecurityException refused) { return false; }
    }

    private static boolean sameBytes(File first, File second) {
        try {
            if (!first.isFile() || !second.isFile() || first.length() != second.length()) return false;
            byte[] a = BackupFiles.readFile(first, EncryptedConfigBackup.MAX_BACKUP_BYTES);
            byte[] b = BackupFiles.readFile(second, EncryptedConfigBackup.MAX_BACKUP_BYTES);
            try { return Arrays.equals(a, b); } finally { EncryptedConfigBackup.clear(a); EncryptedConfigBackup.clear(b); }
        } catch (Exception unreadable) { return false; }
    }

    /** Seam for the durable write of a rescue copy; production uses the atomic writer. */
    interface RescueWriter { void write(File target, byte[] data) throws Exception; }

    private static final RescueWriter ATOMIC_RESCUE = new RescueWriter() {
        public void write(File target, byte[] data) throws Exception { BackupFiles.atomicWrite(target, data); }
    };

    /**
     * Content-addressed name of the rescue copy that holds these exact bytes.
     *
     * <p>Deliberately identical to {@code GatewayServer.rescueNameFor}: the recovery state
     * already stores a damaged configuration under that name, so preserving the same bytes again
     * must reuse the existing file instead of adding a second copy.
     */
    static String rescueNameFor(byte[] original) {
        if (original == null || original.length == 0) return "config.corrupt-empty.json";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(original);
            try {
                StringBuilder hex = new StringBuilder();
                for (int i = 0; i < 8; i++) hex.append(String.format(java.util.Locale.ROOT, "%02x", digest[i] & 255));
                return "config.corrupt-" + hex + ".json";
            } finally { EncryptedConfigBackup.clear(digest); }
        } catch (Exception unavailableDigest) {
            // Unreachable from a restore, whose CAS anchor already required SHA-256.
            return "config.corrupt-" + System.currentTimeMillis() + ".json";
        }
    }

    static String preserveDamaged(File config, byte[] expectedSha256, byte[] damaged) throws Exception {
        return preserveDamaged(config, expectedSha256, damaged, ATOMIC_RESCUE);
    }

    /**
     * Preserve an unparseable durable configuration in an immutable, content-addressed copy and
     * return that copy's name.
     *
     * <p>Fails closed and writes nothing when the on-disk bytes are no longer the bytes the
     * caller verified, when the copy cannot be written, or when it cannot be read back identical
     * to those bytes. An existing copy is never replaced: identical content is reused, different
     * content under the same name is a conflict.
     */
    static String preserveDamaged(File config, byte[] expectedSha256, byte[] damaged, RescueWriter writer) throws Exception {
        if (config == null || writer == null || expectedSha256 == null || expectedSha256.length != 32 || damaged == null)
            throw new IllegalArgumentException("damaged configuration");
        if (damaged.length > EncryptedConfigBackup.MAX_CONFIG_BYTES) throw new IllegalArgumentException("damaged configuration size");
        File directory = config.getAbsoluteFile().getParentFile();
        if (directory == null || !directory.isDirectory()) throw new IOException("missing directory");
        byte[] disk = BackupFiles.readFile(config, EncryptedConfigBackup.MAX_CONFIG_BYTES);
        try {
            byte[] actual = MessageDigest.getInstance("SHA-256").digest(disk);
            boolean unchanged;
            try { unchanged = MessageDigest.isEqual(expectedSha256, actual); }
            finally { EncryptedConfigBackup.clear(actual); }
            // The digest proves the file was not replaced since the preview; the byte comparison
            // proves the copy describes exactly the state that is about to be replaced.
            if (!unchanged || !Arrays.equals(disk, damaged)) throw new IllegalStateException("configuration changed");
        } finally { EncryptedConfigBackup.clear(disk); }
        EncryptedConfigBackup.checkInterrupted();
        String name = rescueNameFor(damaged);
        File rescue = new File(directory, name);
        if (rescue.exists()) {
            if (!rescue.isFile()) throw new IllegalStateException("rescue copy unavailable");
            byte[] existing = BackupFiles.readFile(rescue, EncryptedConfigBackup.MAX_CONFIG_BYTES);
            try { if (!Arrays.equals(existing, damaged)) throw new IllegalStateException("rescue copy conflict"); }
            finally { EncryptedConfigBackup.clear(existing); }
            return name;
        }
        boolean written = false;
        try {
            writer.write(rescue, damaged);
            written = true;
            byte[] back = BackupFiles.readFile(rescue, EncryptedConfigBackup.MAX_CONFIG_BYTES);
            try { if (!Arrays.equals(back, damaged)) throw new IllegalStateException("rescue copy verification failed"); }
            finally { EncryptedConfigBackup.clear(back); }
            return name;
        } catch (Exception failure) {
            // Never leave a file that claims to hold these bytes but does not.
            if (written && rescue.exists() && !rescue.delete())
                failure.addSuppressed(new IOException("rescue copy left behind"));
            throw failure;
        }
    }
}
