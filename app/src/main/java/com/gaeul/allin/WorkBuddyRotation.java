package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Private crash recovery for a single CN sign-in. Only the old generation can open it. */
final class WorkBuddyRotation {
    private final File file;
    private final byte[] scope;

    WorkBuddyRotation(File config, String id) throws Exception {
        scope = ("workbuddy-cn-v1\0" + config.getName() + "\0" + id).getBytes(StandardCharsets.UTF_8);
        String name = MediaBase64.urlNoPadding(MessageDigest.getInstance("SHA-256").digest(scope));
        file = new File(config.getAbsoluteFile().getParentFile(), "wb-" + name + ".rotation");
    }

    private Cipher cipher(int mode, JSONObject old, byte[] iv) throws Exception {
        String refresh = old.getString("refresh");
        if (refresh.isEmpty()) throw new IOException("Missing refresh generation");
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        hash.update(scope);
        hash.update((byte) 0);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(hash.digest(refresh.getBytes(StandardCharsets.UTF_8)), "AES"),
                new GCMParameterSpec(128, iv));
        c.updateAAD(scope);
        c.updateAAD(old.optString("uid").getBytes(StandardCharsets.UTF_8));
        c.updateAAD(("\0" + old.optString("access")).getBytes(StandardCharsets.UTF_8));
        return c;
    }

    void save(JSONObject old, JSONObject next) throws Exception {
        JSONObject fields = new JSONObject();
        for (String k : WorkBuddyAuth.ROTATING_FIELDS) if (next.has(k)) fields.put(k, next.get(k));
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        byte[] body = cipher(Cipher.ENCRYPT_MODE, old, iv).doFinal(fields.toString().getBytes(StandardCharsets.UTF_8));
        boolean durable = AtomicConfigFile.writePrivateFence(file, MediaBase64.standard(iv) + "." + MediaBase64.standard(body));
        GatewayServer.syncCredentialDirectory(file.getParentFile(), durable);
    }

    JSONObject load(JSONObject old) throws Exception {
        if (!file.isFile() || file.length() > 262144) return null;
        byte[] data = new byte[(int) file.length()];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) { in.readFully(data); }
        String s = new String(data, StandardCharsets.US_ASCII);
        if (s.indexOf('.') != 16) return null;
        byte[] iv = MediaBase64.decodeStandard(s.substring(0,16));
        byte[] body = cipher(Cipher.DECRYPT_MODE, old, iv).doFinal(MediaBase64.decodeStandard(s.substring(17)));
        JSONObject fields = new JSONObject(new String(body, StandardCharsets.UTF_8));
        JSONObject next = new JSONObject(old.toString());
        for (String k : WorkBuddyAuth.ROTATING_FIELDS) {
            if (fields.has(k)) next.put(k, fields.get(k)); else next.remove(k);
        }
        return next;
    }

    void clear() { if (file.exists()) file.delete(); }
}
