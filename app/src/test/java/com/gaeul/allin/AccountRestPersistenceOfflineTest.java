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
        check(!store.clear(provider, "remove-one") && !store.isDisabled(provider, "remove-one", now), "single clear pending, still clears runtime");
        check(store.clearProvider(provider) == 0 && !store.isDisabled(provider, "remove-all", now), "bulk clear reports no durable records");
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
        check(!restarted.isDisabled(provider, "remove-one", now) && !restarted.isDisabled(provider, "remove-all", now)
                && restarted.isDisabled(provider, "new", now), "latest state survives reopening after recovery");
        System.out.println("AccountRestPersistenceOfflineTest passed");
    }
}
