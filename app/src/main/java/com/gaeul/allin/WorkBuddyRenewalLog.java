package com.gaeul.allin;

import com.gaeul.allin.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** CN only. No remote text, tokens, raw IDs, names or URLs. Keep the first denial across restarts. */
final class WorkBuddyRenewalLog {
    enum Event { LOGIN, START, EDGE_401, REVOKED, NOT_SENT, UNKNOWN, TRANSIENT, BLOCKED,
        UNCHANGED, ROTATED, UPDATED, SAVED, WRITE_FAILED, MEMORY_ONLY, RECOVERED, CONFLICT }
    enum Source { LOGIN, REQUEST, BILLING, CHECKIN, SCHEDULE }
    private static File file(File config) {
        return new File(config.getAbsoluteFile().getParentFile(),config.getName()+".wb-renewals");
    }
    static String slot(String id) throws Exception {
        return MediaBase64.urlNoPadding(MessageDigest.getInstance("SHA-256")
                .digest(("wb-log:"+id).getBytes(StandardCharsets.UTF_8))).substring(0,16);
    }
    static synchronized JSONObject snapshot(File config) {
        try {
            if(config==null)return new JSONObject();
            File f=file(config);
            if(!f.isFile() || f.length()>1048576)return new JSONObject();
            byte[] b=new byte[(int)f.length()];
            try(DataInputStream in=new DataInputStream(new FileInputStream(f))){in.readFully(b);}
            return new JSONObject(new String(b,StandardCharsets.UTF_8));
        } catch(Exception ignored){return new JSONObject();}
    }
    static synchronized void add(File config,String id,Source source,boolean forced,boolean ahead,
                                 Event event,JSONObject account,WorkBuddyAuth.Failure error) {
        if(config==null || id==null)return;
        try {
            String key=slot(id);
            JSONObject all=snapshot(config), row=all.optJSONObject(key);
            if(row==null){
                if(all.length()>=128){
                    String oldest=null;
                    for(String k:all.keySet())if(oldest==null || all.getJSONObject(k).optLong("at")<all.getJSONObject(oldest).optLong("at"))oldest=k;
                    if(oldest!=null)all.remove(oldest);
                }
                row=new JSONObject().put("events",new JSONArray());
                all.put(key,row);
            }
            long now=System.currentTimeMillis();
            JSONObject e=new JSONObject().put("at",now).put("source",source.name()).put("event",event.name())
                    .put("forced",forced).put("ahead",ahead);
            if(account!=null)e.put("issuedAt",WorkBuddyAuth.accessIssuedAtMs(account))
                    .put("expires",account.optLong("expires")).put("refreshExpiresAt",account.optLong("refreshExpiresAt"));
            if(error!=null)e.put("http",error.status).put("code",error.code)
                    .put("send",error.notSent?"NOT_SENT":error.status>0?"RESPONSE":"UNKNOWN");
            if(event==Event.LOGIN){
                if(row.has("firstFailure"))row.put("previousFailure",row.remove("firstFailure"));
                row.put("loginAt",now);
            }
            if((error!=null || event==Event.UNKNOWN || event==Event.WRITE_FAILED || event==Event.MEMORY_ONLY || event==Event.CONFLICT)
                    && !row.has("firstFailure"))row.put("firstFailure",e);
            row.put("at",now);
            JSONArray events=row.getJSONArray("events");
            while(events.length()>=16)events.remove(0);
            events.put(e);
            AtomicConfigFile.writePrivateFence(file(config),all.toString());
        } catch(Exception ignored){ /* A diagnostic failure must never interrupt a rotation. */ }
    }
}
