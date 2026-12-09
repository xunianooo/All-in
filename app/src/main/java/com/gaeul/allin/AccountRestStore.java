package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 独立运行态账号长期停用持久化存储（{@code account_rests.json}）。
 *
 * 用于持久化诸如 Antigravity Google 403 ToS 停用等明确上游账号级停用态（上限 30 天）：
 * - 不修改 {@code config.json} 的 {@code enabled} 字段，不污染账号 JSON 导出与加密备份；
 * - 原子写盘（临时文件 + fsync + rename），支持一键手动解除与同账号重登自清。
 */
final class AccountRestStore {
    static final long MAX_DISABLE_MS = 30L * 24L * 60L * 60L * 1000L;
    private static final int MAX_ENTRIES = 256;

    static final class Record {
        final String provider;
        final String accountId;
        final String by;
        final String vendor;
        final long untilMs;
        final long recordedAtMs;
        final String reason;

        Record(String provider, String accountId, String by, String vendor,
               long untilMs, long recordedAtMs, String reason) {
            this.provider = provider;
            this.accountId = accountId;
            this.by = by;
            this.vendor = vendor;
            this.untilMs = untilMs;
            this.recordedAtMs = recordedAtMs;
            this.reason = reason == null ? "" : reason;
        }

        JSONObject toJson() {
            return new JSONObject()
                    .put("provider", provider)
                    .put("accountId", accountId)
                    .put("by", by)
                    .put("vendor", vendor)
                    .put("until", untilMs)
                    .put("recordedAt", recordedAtMs)
                    .put("reason", reason);
        }
    }

    static final class ClearResult {
        final boolean existed;
        final boolean persisted;

        ClearResult(boolean existed, boolean persisted) {
            this.existed = existed;
            this.persisted = persisted;
        }
    }

    private File file;
    private boolean loaded;
    private boolean persistenceUnconfirmed;
    private long lastWriteNanos;

    synchronized boolean persistenceUnconfirmed() {
        return persistenceUnconfirmed;
    }

    synchronized void retryPersistenceIfDue(long nowNanos) {
        if (persistenceUnconfirmed && nowNanos - lastWriteNanos >= 30_000_000_000L) saveLocked();
    }
    private long clearSeq = 0L;
    private final LinkedHashMap<String, Record> records = new LinkedHashMap<String, Record>();
    private final LinkedHashMap<String, Long> clearedEpoch = new LinkedHashMap<String, Long>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private final LinkedHashMap<String, Long> providerClearedEpoch = new LinkedHashMap<String, Long>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    synchronized void bindFile(File targetFile) {
        if (targetFile == null) return;
        if (this.file != null && this.file.getAbsolutePath().equals(targetFile.getAbsolutePath()) && loaded) {
            return;
        }
        this.file = targetFile;
        this.records.clear();
        this.persistenceUnconfirmed = false;
        this.loaded = true;
        loadLocked(System.currentTimeMillis());
    }

    static String key(String provider, String accountId) {
        if (provider == null || accountId == null) return "";
        String p = provider.trim();
        String a = accountId.trim();
        return (p.isEmpty() || a.isEmpty()) ? "" : (p + ":" + a);
    }

    synchronized boolean isDisabled(String provider, String accountId, long nowMs) {
        return getActive(provider, accountId, nowMs) != null;
    }

    synchronized Record getActive(String provider, String accountId, long nowMs) {
        String k = key(provider, accountId);
        if (k.isEmpty()) return null;
        Record r = records.get(k);
        if (r == null) return null;
        if (r.untilMs <= nowMs) {
            records.remove(k);
            saveLocked();
            return null;
        }
        return r;
    }

    synchronized long currentEpoch() {
        return clearSeq;
    }

    synchronized boolean markDisabled(String provider, String accountId, String vendor, String safeReason, long nowMs) {
        return markDisabled(provider, accountId, vendor, safeReason, nowMs, currentEpoch());
    }

    synchronized boolean markDisabled(String provider, String accountId, String vendor, String safeReason, long nowMs, long requestEpoch) {
        String k = key(provider, accountId);
        if (k.isEmpty()) return false;
        String p = provider.trim();
        Long accCut = clearedEpoch.get(k);
        Long provCut = providerClearedEpoch.get(p);
        long cut = Math.max(accCut == null ? 0L : accCut.longValue(), provCut == null ? 0L : provCut.longValue());
        if (requestEpoch < cut) return false;
        String cleanReason = safeReason == null ? "" : safeReason.trim();
        if (cleanReason.length() > 240) cleanReason = cleanReason.substring(0, 240);
        long until = nowMs + MAX_DISABLE_MS;
        Record rec = new Record(p, accountId.trim(), "disabled",
                vendor == null || vendor.trim().isEmpty() ? "Upstream" : vendor.trim(),
                until, nowMs, cleanReason);
        records.put(k, rec);
        pruneLocked(nowMs);
        // A confirmed provider suspension takes effect in memory even if storage is unavailable.
        return saveLocked();
    }

    synchronized ClearResult clearWithStatus(String provider, String accountId) {
        String k = key(provider, accountId);
        if (k.isEmpty()) return new ClearResult(false, true);
        Long prevEpoch = clearedEpoch.put(k, ++clearSeq);
        Record removed = records.remove(k);
        if (removed != null) {
            boolean previousUnconfirmed = persistenceUnconfirmed;
            if (!saveLocked()) {
                records.put(k, removed);
                persistenceUnconfirmed = previousUnconfirmed;
                if (prevEpoch == null) clearedEpoch.remove(k);
                else clearedEpoch.put(k, prevEpoch);
                return new ClearResult(true, false);
            }
            return new ClearResult(true, true);
        }
        return new ClearResult(false, true);
    }

    synchronized boolean clear(String provider, String accountId) {
        String k = key(provider, accountId);
        if (k.isEmpty()) return false;
        clearedEpoch.put(k, ++clearSeq);
        Record removed = records.remove(k);
        return removed != null && saveLocked();
    }

    synchronized int clearProvider(String provider) {
        if (provider == null || provider.trim().isEmpty()) return 0;
        String target = provider.trim();
        providerClearedEpoch.put(target, ++clearSeq);
        int removed = 0;
        Iterator<Map.Entry<String, Record>> it = records.entrySet().iterator();
        while (it.hasNext()) {
            Record rec = it.next().getValue();
            if (rec != null && target.equals(rec.provider)) {
                it.remove();
                removed++;
            }
        }
        return removed > 0 && !saveLocked() ? 0 : removed;
    }

    static void reconcileAntigravity(AccountRestStore store, JSONObject beforeConfig, JSONObject afterConfig) {
        if (store == null) return;
        Map<String, JSONObject> afterAccounts = extractAntigravityAccounts(afterConfig);
        if (afterAccounts.isEmpty()) {
            store.clearProvider("antigravity");
            return;
        }
        Map<String, JSONObject> beforeAccounts = extractAntigravityAccounts(beforeConfig);
        for (Map.Entry<String, JSONObject> entry : afterAccounts.entrySet()) {
            String id = entry.getKey();
            JSONObject prev = beforeAccounts.get(id);
            if (prev == null || !antigravityIdentityEquivalent(prev, entry.getValue())) {
                store.clear("antigravity", id);
            }
        }
        JSONObject snap = store.snapshot(System.currentTimeMillis());
        Iterator<String> keys = snap.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            JSONObject entry = snap.optJSONObject(k);
            if (entry != null && "antigravity".equals(entry.optString("provider", ""))) {
                String accId = entry.optString("accountId", "").trim();
                if (!accId.isEmpty() && (beforeConfig == null || !afterAccounts.containsKey(accId))) {
                    store.clear("antigravity", accId);
                }
            }
        }
    }

    private static Map<String, JSONObject> extractAntigravityAccounts(JSONObject config) {
        Map<String, JSONObject> out = new LinkedHashMap<String, JSONObject>();
        if (config == null) return out;
        JSONArray providers = config.optJSONArray("providers");
        if (providers == null) return out;
        for (int i = 0; i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p != null && "antigravity".equals(p.optString("id", ""))) {
                JSONArray accounts = p.optJSONArray("accounts");
                if (accounts == null) break;
                for (int j = 0; j < accounts.length(); j++) {
                    JSONObject acc = accounts.optJSONObject(j);
                    if (acc == null) continue;
                    String id = acc.optString("id", "").trim();
                    if (!id.isEmpty()) out.put(id, acc);
                }
                break;
            }
        }
        return out;
    }

    /** 主账号身份锚点（用于判定是否为同一上游账号，忽略单侧补写或历史备份缺失）。 */
    private static final String[] ANTIGRAVITY_PRIMARY_ANCHOR_KEYS = new String[] {
            "refresh", "refreshToken", "refresh_token",
            "email", "accountId", "account_id", "uid",
            "project", "projectId", "project_id", "managedProjectId",
            "apiKey", "api_key", "key"
    };

    /** 显式目标端点（增删或变更端点视为切换上游目标）。 */
    private static final String[] ANTIGRAVITY_ENDPOINT_KEYS = new String[] {
            "baseUrl", "endpoint"
    };

    /** 认证模式限定词（双方均非空且冲突时视为切换认证方式，忽略默认省略）。 */
    private static final String[] ANTIGRAVITY_MODE_KEYS = new String[] {
            "authMode", "auth_mode", "type"
    };

    /** 短期会话访问令牌（存在主锚点时忽略其自动续期波动；仅无主锚点历史裸令牌夹具回退比对）。 */
    private static final String[] ANTIGRAVITY_EPHEMERAL_TOKEN_KEYS = new String[] {
            "access", "token", "accessToken", "access_token",
            "idToken", "id_token"
    };

    private static boolean antigravityIdentityEquivalent(JSONObject a, JSONObject b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        for (String k : ANTIGRAVITY_ENDPOINT_KEYS) {
            String va = a.isNull(k) ? "" : a.optString(k, "").trim();
            String vb = b.isNull(k) ? "" : b.optString(k, "").trim();
            if (!va.equals(vb)) return false;
        }
        for (String k : ANTIGRAVITY_MODE_KEYS) {
            String va = a.isNull(k) ? "" : a.optString(k, "").trim();
            String vb = b.isNull(k) ? "" : b.optString(k, "").trim();
            if (!va.isEmpty() && !vb.isEmpty() && !va.equalsIgnoreCase(vb)) return false;
        }
        boolean anyAnchorA = false;
        boolean anyAnchorB = false;
        boolean sharedAnchor = false;
        for (String k : ANTIGRAVITY_PRIMARY_ANCHOR_KEYS) {
            String va = a.isNull(k) ? "" : a.optString(k, "").trim();
            String vb = b.isNull(k) ? "" : b.optString(k, "").trim();
            if (!va.isEmpty()) anyAnchorA = true;
            if (!vb.isEmpty()) anyAnchorB = true;
            if (!va.isEmpty() && !vb.isEmpty()) {
                boolean eq = "email".equals(k) ? va.equalsIgnoreCase(vb) : va.equals(vb);
                if (!eq) return false;
                sharedAnchor = true;
            }
        }
        if (anyAnchorA || anyAnchorB) {
            // 至少存在一个一致的主锚点且双方非空主锚点零冲突，即视为同一账号（容忍备份/补写 project/uid 等字段缺省）
            return sharedAnchor;
        }
        // 双方均无任何主锚点（历史裸 token 夹具）时回退严格比对短期令牌
        for (String k : ANTIGRAVITY_EPHEMERAL_TOKEN_KEYS) {
            String va = a.isNull(k) ? "" : a.optString(k, "").trim();
            String vb = b.isNull(k) ? "" : b.optString(k, "").trim();
            if (!va.equals(vb)) return false;
        }
        return true;
    }

    synchronized JSONObject snapshot(long nowMs) {
        boolean changed = pruneLocked(nowMs);
        if (changed) saveLocked();
        JSONObject out = new JSONObject();
        for (Map.Entry<String, Record> e : records.entrySet()) {
            out.put(e.getKey(), e.getValue().toJson());
        }
        return out;
    }

    private boolean pruneLocked(long nowMs) {
        boolean changed = false;
        Iterator<Map.Entry<String, Record>> it = records.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().untilMs <= nowMs) {
                it.remove();
                changed = true;
            }
        }
        while (records.size() > MAX_ENTRIES) {
            Iterator<String> oldest = records.keySet().iterator();
            if (!oldest.hasNext()) break;
            oldest.next();
            oldest.remove();
            changed = true;
        }
        return changed;
    }

    private void loadLocked(long nowMs) {
        if (file == null || !file.isFile()) return;
        try {
            long len = file.length();
            if (len <= 0 || len > 512 * 1024) return;
            byte[] buf = new byte[(int) len];
            int read = 0;
            try (FileInputStream in = new FileInputStream(file)) {
                while (read < buf.length) {
                    int n = in.read(buf, read, buf.length - read);
                    if (n < 0) break;
                    read += n;
                }
            }
            String text = new String(buf, 0, read, StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(text);
            JSONObject entries = root.optJSONObject("entries");
            if (entries == null) return;
            Iterator<String> it = entries.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONObject o = entries.optJSONObject(k);
                if (o == null) continue;
                String provider = o.optString("provider", "").trim();
                String accountId = o.optString("accountId", "").trim();
                long until = o.optLong("until", 0L);
                if (provider.isEmpty() || accountId.isEmpty() || until <= nowMs) continue;
                long cappedUntil = Math.min(until, nowMs + MAX_DISABLE_MS);
                records.put(key(provider, accountId), new Record(
                        provider, accountId,
                        o.optString("by", "disabled"),
                        o.optString("vendor", "Upstream"),
                        cappedUntil,
                        o.optLong("recordedAt", nowMs),
                        o.optString("reason", "")));
            }
            pruneLocked(nowMs);
        } catch (Exception ignored) {
            records.clear();
        }
    }

    private boolean saveLocked() {
        lastWriteNanos = System.nanoTime();
        persistenceUnconfirmed = !writeLocked();
        return !persistenceUnconfirmed;
    }

    private boolean writeLocked() {
        if (file == null) return true;
        File abs = file.getAbsoluteFile();
        File parent = abs.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        File tmp = parent != null ? new File(parent, abs.getName() + ".tmp") : new File(abs.getName() + ".tmp");
        try {
            JSONObject entries = new JSONObject();
            for (Map.Entry<String, Record> e : records.entrySet()) {
                entries.put(e.getKey(), e.getValue().toJson());
            }
            JSONObject root = new JSONObject().put("version", 1).put("entries", entries);
            byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            AtomicConfigFile.replace(tmp, abs);
            return true;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }
}
