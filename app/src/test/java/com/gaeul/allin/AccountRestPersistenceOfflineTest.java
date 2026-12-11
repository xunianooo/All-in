package com.gaeul.allin;

import java.nio.file.Files;
import java.nio.file.Path;

public final class AccountRestPersistenceOfflineTest {
    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path file = Files.createTempDirectory("account-rest-persistence-").resolve("account_rests.json");
        String provider = "antigravity";
        long now = System.currentTimeMillis();
        AccountRestStore store = new AccountRestStore();
        store.bindFile(file.toFile());
        check(store.markDisabled(provider, "remove-one", "Google", "fixture", now), "seed record");
        check(store.markDisabled(provider, "remove-all", "Google", "fixture", now), "seed bulk record");
        Path tmp = Files.createDirectory(file.resolveSibling("account_rests.json.tmp"));
        Path blocker = Files.write(tmp.resolve("block-write"), new byte[]{1});
        byte[] old = Files.readAllBytes(file);
        long epochBeforeFailure = store.currentEpoch();
        check(!store.clear(provider, "remove-one") && store.isDisabled(provider, "remove-one", now),
                "unpersisted single clear restores the runtime record");
        check(store.clearProvider(provider) == 0 && store.isDisabled(provider, "remove-all", now),
                "unpersisted bulk clear restores the runtime records");
        check(store.currentEpoch() == epochBeforeFailure, "failed clears do not fence pending upstream observations");
        check(!store.markDisabled(provider, "new", "Google", "fixture", now) && store.isDisabled(provider, "new", now),
                "disk failure reported while upstream suspension continues to protect this process");
        check(store.persistenceUnconfirmed() && java.util.Arrays.equals(old, Files.readAllBytes(file)), "old file retained atomically");
        AccountRestStore.ClearResult clear = store.clearWithStatus(provider, "new");
        check(!clear.persisted && store.isDisabled(provider, "new", now) && store.persistenceUnconfirmed(),
                "failed explicit clear rolls back only that clear and keeps pending suspension");
        Files.delete(blocker);
        Files.delete(tmp);
        store.retryPersistenceIfDue(System.nanoTime());
        check(store.persistenceUnconfirmed(), "do not immediately repeat a failed write on every status request");
        store.retryPersistenceIfDue(System.nanoTime() + 31_000_000_000L);
        check(!store.persistenceUnconfirmed(), "recovered disk accepts pending state");
        AccountRestStore restarted = new AccountRestStore();
        restarted.bindFile(file.toFile());
        check(restarted.isDisabled(provider, "remove-one", now) && restarted.isDisabled(provider, "remove-all", now)
                && restarted.isDisabled(provider, "new", now), "failed clears stay rolled back after reopening");
        check(restarted.clear(provider, "remove-one"), "explicit retry persists the single clear");
        check(restarted.clearProvider(provider) == 2, "explicit retry persists the bulk clear");
        AccountRestStore cleared = new AccountRestStore();
        cleared.bindFile(file.toFile());
        check(!cleared.isDisabled(provider, "remove-one", now) && !cleared.isDisabled(provider, "remove-all", now)
                && !cleared.isDisabled(provider, "new", now), "successful retries survive reopening");
        System.out.println("AccountRestPersistenceOfflineTest passed");
    }
}
