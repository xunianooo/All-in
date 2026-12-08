package com.gaeul.allin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

public class EncryptedConfigBackupOfflineTest {
    interface Checked { void run() throws Exception; }
    static void fails(Checked c) throws Exception { try { c.run(); throw new AssertionError("expected failure"); } catch (AssertionError e) { throw e; } catch (Exception expected) {} }
    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static char[] pass() { return "test passphrase".toCharArray(); }
    static class Fake implements BackupCoordinator.Backend {
        byte[] state; boolean fail;
        Fake(byte[] state) { this.state = state.clone(); }
        public byte[] readConfig() { return state.clone(); }
        public void restoreIfUnchanged(byte[] hash, byte[] replacement, byte[] snapshot) throws Exception {
            if (!MessageDigest.isEqual(hash, MessageDigest.getInstance("SHA-256").digest(state))) throw new IllegalStateException("CAS");
            byte[] old = state.clone();
            try { state = replacement.clone(); if (fail) throw new Exception("injected"); }
            catch (Exception e) { state = old; throw e; }
        }
    }
    public static void main(String[] args) throws Exception {
        byte[] config = bytes("{\"server\":{},\"providers\":[{\"id\":\"test\",\"accounts\":[{}],\"keys\":[\"secret\"]}]}");
        char[] password = pass(); byte[] encrypted = EncryptedConfigBackup.encrypt(config, password);
        for (char c : password) if (c != 0) throw new AssertionError("password uncleared");
        if (!Arrays.equals(config, EncryptedConfigBackup.decrypt(encrypted, pass()))) throw new AssertionError("roundtrip");
        fails(() -> EncryptedConfigBackup.decrypt(encrypted, "wrong".toCharArray()));
        byte[] tampered = encrypted.clone(); tampered[tampered.length - 1] ^= 1; fails(() -> EncryptedConfigBackup.decrypt(tampered, pass()));
        byte[] version = encrypted.clone(); version[4] = 2; fails(() -> EncryptedConfigBackup.decrypt(version, pass()));
        fails(() -> EncryptedConfigBackup.decrypt(new byte[EncryptedConfigBackup.MAX_BACKUP_BYTES + 1], pass()));
        StringBuilder deep = new StringBuilder("{\"server\":{},\"providers\":[],\"x\":");
        int overDepth = EncryptedConfigBackup.MAX_DEPTH + 2;
        for (int i=0;i<overDepth;i++) deep.append('['); for (int i=0;i<overDepth;i++) deep.append(']'); deep.append('}');
        fails(() -> EncryptedConfigBackup.validateConfig(bytes(deep.toString())));
        StringBuilder many = new StringBuilder("{\"server\":{},\"providers\":[],\"x\":[");
        int overNodes = EncryptedConfigBackup.MAX_NODES + 1;
        for (int i=0;i<overNodes;i++) { if(i>0) many.append(','); many.append('0'); } many.append("]}");
        fails(() -> EncryptedConfigBackup.validateConfig(bytes(many.toString())));
        for (String invalid : new String[]{"{providers:[{}],server:{}}", "{\"server\":{\"authKey\":[]},\"providers\":[]}",
            "{\"server\":{},\"providers\":[{\"id\":\"p\",\"accounts\":[1]}]}",
            "{\"server\":{},\"providers\":[{\"id\":\"p\",\"keys\":[true]}]}",
            "{\"server\":{},\"providers\":[{\"id\":\"p\"},{\"id\":\"p\"}]}",
            "{\"server\":{},\"providers\":[],}", "{\"server\":{},\"providers\":[],\"schemaVersion\":99}",
            "{\"server\":{},\"providers\":[],\"affinity\":{\"enabled\":1}}",
            "{\"server\":{},\"providers\":[],\"outbound\":{\"p\":{\"shared\":{\"rpm\":-1}}}}"})
            fails(() -> EncryptedConfigBackup.validateConfig(bytes(invalid)));
        EncryptedConfigBackup.validateConfig(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(java.nio.file.Files.exists(java.nio.file.Paths.get("src/main/assets/default_config.json"))?"src/main/assets/default_config.json":"app/src/main/assets/default_config.json")));
        Fake f = new Fake(config); BackupCoordinator.Preview p = BackupCoordinator.preview(f, encrypted, pass());
        f.state = bytes("{\"server\":{\"port\":1},\"providers\":[]}"); byte[] changed = f.state.clone();
        fails(() -> BackupCoordinator.apply(f, p, pass())); if (!Arrays.equals(changed, f.state)) throw new AssertionError("CAS");
        final Fake failing = new Fake(config); failing.fail = true;
        BackupCoordinator.Preview p2 = BackupCoordinator.preview(failing, encrypted, pass());
        fails(() -> BackupCoordinator.apply(failing, p2, pass())); if (!Arrays.equals(config, failing.state)) throw new AssertionError("rollback");
        Thread.currentThread().interrupt(); fails(() -> EncryptedConfigBackup.decrypt(encrypted, pass())); Thread.interrupted();

        // Version 2 backup: carries matched account refresh protection + manifest digests, verifies tamper, merges monotonically.
        java.nio.file.Path srcDir = java.nio.file.Files.createTempDirectory("backup-v2-src-");
        java.nio.file.Path dstDir = java.nio.file.Files.createTempDirectory("backup-v2-dst-");
        byte[] v2Config = bytes("{\"server\":{},\"providers\":["
                + "{\"id\":\"workbuddy\",\"accounts\":[{\"id\":\"wb1\",\"refresh\":\"wb-rt-spent\",\"access\":\"wb-acc\"}]},"
                + "{\"id\":\"minimax-code\",\"accounts\":[{\"id\":\"mm1\",\"refresh\":\"mm-rt-spent\",\"access\":\"mm-acc\"}]}"
                + "]}");
        String wbDigest = AccountTransferProtection.digest("workbuddy", "wb-rt-spent");
        String localNewerDigest = AccountTransferProtection.digest("workbuddy", "wb-rt-newer-local");
        java.nio.file.Files.write(srcDir.resolve("refresh-uncertain.workbuddy.fence"),
                ("s workbuddy " + wbDigest + "\n").getBytes(StandardCharsets.US_ASCII));
        MiniMaxRefreshJournal srcMm = MiniMaxTestJournal.fixture(srcDir.toFile());
        MiniMaxRefreshJournal.Ticket mmT = srcMm.begin("mm1", "mm-rt-spent");
        srcMm.complete(mmT);
        byte[] capturedProtection = BackupProtectionState.capture(srcDir.toFile(), v2Config, srcMm);
        String protText = new String(capturedProtection, StandardCharsets.UTF_8);
        if (protText.contains("wb-rt-spent") || protText.contains("mm-rt-spent") || protText.contains("mm1"))
            throw new AssertionError("protection payload leaked raw credential or account id");
        byte[] v2Cipher = EncryptedConfigBackup.encryptV2(v2Config, capturedProtection, pass());
        try (EncryptedConfigBackup.Payload pV2 = EncryptedConfigBackup.decryptPayload(v2Cipher, pass())) {
            if (pV2.version != 2 || !pV2.protectionIncluded || pV2.protectedEntries != 2 || !Arrays.equals(v2Config, pV2.config))
                throw new AssertionError("v2 roundtrip mismatch");
        }
        // Legacy v1 decryptPayload clearly marks protectionIncluded=false
        try (EncryptedConfigBackup.Payload pV1 = EncryptedConfigBackup.decryptPayload(encrypted, pass())) {
            if (pV1.version != 1 || pV1.protectionIncluded || pV1.protection != null)
                throw new AssertionError("v1 payload metadata mismatch");
        }
        // Flipping header flags or ciphertext fails GCM AAD authentication
        byte[] badFlags = v2Cipher.clone(); badFlags[7] ^= 1;
        fails(() -> EncryptedConfigBackup.decryptPayload(badFlags, pass()));
        byte[] badBody = v2Cipher.clone(); badBody[badBody.length - 1] ^= 1;
        fails(() -> EncryptedConfigBackup.decryptPayload(badBody, pass()));

        // Monotonic union restore onto a different device that already has newer local spent record
        java.nio.file.Files.write(dstDir.resolve("refresh-uncertain.workbuddy.fence"),
                ("s workbuddy " + localNewerDigest + "\n").getBytes(StandardCharsets.US_ASCII));
        MiniMaxRefreshJournal dstMm = MiniMaxTestJournal.fixture(dstDir.toFile());
        BackupProtectionState.mergeMonotonically(dstDir.toFile(), v2Config, capturedProtection, dstMm);
        java.util.Map<String, String> mergedFences = AccountTransferProtection.readAllFromDirectory(dstDir.toFile());
        if (!"spent".equals(mergedFences.get(localNewerDigest)) || !"spent".equals(mergedFences.get(wbDigest)))
            throw new AssertionError("monotonic merge lost local or backup fence");
        if (!"spent".equals(dstMm.protectionTag("mm-rt-spent")))
            throw new AssertionError("new-device MiniMax journal did not absorb backup spent fence");

        // Second-pass hardening regressions:
        // 1) Damaged legacy refresh-uncertain.fence fails closed even with empty fences
        java.nio.file.Path corruptLegacyDir = java.nio.file.Files.createTempDirectory("backup-v2-legacy-bad-");
        java.nio.file.Files.write(corruptLegacyDir.resolve("refresh-uncertain.fence"), "bad line\n".getBytes(StandardCharsets.US_ASCII));
        byte[] emptyProt = bytes("{\"schemaVersion\":1,\"scope\":\"matched_account_fences\",\"fences\":{}}");
        fails(() -> BackupProtectionState.mergeMonotonically(corruptLegacyDir.toFile(), config, emptyProt, MiniMaxTestJournal.fixture(corruptLegacyDir.toFile())));

        // 2) Damaged minimax-refresh.journal fails closed in BOTH capture() and mergeMonotonically() even when config has no minimax-code accounts
        java.nio.file.Path corruptMmDir = java.nio.file.Files.createTempDirectory("backup-v2-mm-bad-");
        java.nio.file.Files.write(corruptMmDir.resolve("minimax-refresh.journal"), new byte[]{1, 2, 3});
        fails(() -> BackupProtectionState.capture(corruptMmDir.toFile(), config, MiniMaxTestJournal.fixture(corruptMmDir.toFile())));
        fails(() -> BackupProtectionState.mergeMonotonically(corruptMmDir.toFile(), config, emptyProt, MiniMaxTestJournal.fixture(corruptMmDir.toFile())));

        // 3) Strict protection schema rejects fractional schemaVersion and unknown keys
        fails(() -> BackupProtectionState.validate(bytes("{\"schemaVersion\":1.5,\"scope\":\"matched_account_fences\",\"fences\":{}}")));
        fails(() -> BackupProtectionState.validate(bytes("{\"schemaVersion\":1,\"scope\":\"matched_account_fences\",\"fences\":{},\"extra\":1}")));

        // 4) UsageLedger.init(null) + record() never creates relative usage/ dir or throws NPE
        UsageLedger.init(null);
        UsageLedger.Row synthetic = new UsageLedger.Row();
        synthetic.t = System.currentTimeMillis(); synthetic.prov = "paced"; synthetic.model = "m1"; synthetic.status = 200;
        UsageLedger.record(synthetic);
        if (new java.io.File("usage").exists())
            throw new AssertionError("UsageLedger.init(null) leaked relative usage/ dir into working tree");

        // 5) Restore mode classification (same_device vs cross_device vs legacy_unprotected)
        if (!BackupProtectionState.MODE_SAME_DEVICE.equals(BackupProtectionState.classifyRestoreMode(srcDir.toFile(), capturedProtection)))
            throw new AssertionError("same_device mode mismatch");
        if (!BackupProtectionState.MODE_CROSS_DEVICE.equals(BackupProtectionState.classifyRestoreMode(dstDir.toFile(), capturedProtection)))
            throw new AssertionError("cross_device mode mismatch");
        if (!BackupProtectionState.MODE_LEGACY_UNPROTECTED.equals(BackupProtectionState.classifyRestoreMode(srcDir.toFile(), null)))
            throw new AssertionError("legacy_unprotected mode mismatch");

        // 6) Legacy v1 backup restore monotonically fences one-use refresh tokens as unknown (requiring re-auth)
        //    without ever downgrading or removing existing local spent anti-replay fences.
        java.nio.file.Path v1Dir = java.nio.file.Files.createTempDirectory("backup-v1-reauth-");
        String existingSpentDigest = AccountTransferProtection.digest("workbuddy", "wb-rt-spent");
        String freshLegacyDigest = AccountTransferProtection.digest("workbuddy", "wb-rt-legacy-unverified");
        java.nio.file.Files.write(v1Dir.resolve("refresh-uncertain.workbuddy.fence"),
                ("s workbuddy " + existingSpentDigest + "\n").getBytes(StandardCharsets.US_ASCII));
        byte[] v1RestoreConfig = bytes("{\"server\":{},\"providers\":["
                + "{\"id\":\"workbuddy\",\"accounts\":[{\"id\":\"wb1\",\"refresh\":\"wb-rt-spent\"},{\"id\":\"wb2\",\"refresh\":\"wb-rt-legacy-unverified\"}]},"
                + "{\"id\":\"minimax-code\",\"accounts\":[{\"id\":\"mm1\",\"refresh\":\"mm-rt-legacy-unverified\"}]}"
                + "]}");
        MiniMaxRefreshJournal v1Mm = MiniMaxTestJournal.fixture(v1Dir.toFile());
        BackupProtectionState.fenceLegacyBackupOneUseTokens(v1Dir.toFile(), v1RestoreConfig, v1Mm);
        java.util.Map<String, String> v1Fences = AccountTransferProtection.readAllFromDirectory(v1Dir.toFile());
        if (!"spent".equals(v1Fences.get(existingSpentDigest)))
            throw new AssertionError("v1 legacy restore downgraded existing local spent fence");
        if (!"unknown".equals(v1Fences.get(freshLegacyDigest)))
            throw new AssertionError("v1 legacy restore did not fence unverified one-use workbuddy refresh token");
        if (!"unknown".equals(v1Mm.protectionTag("mm-rt-legacy-unverified")))
            throw new AssertionError("v1 legacy restore did not fence unverified MiniMax refresh token");

        System.out.println("EncryptedConfigBackupOfflineTest OK");
    }
}
