package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.*;

/** WorkBuddy OAuth contract aligned with community 0.2.54; never retry an ambiguous refresh POST. */
final class WorkBuddyAuth {
    static String userAgent(boolean ai) { return "WorkBuddy/" + WorkBuddyPolicy.app(ai); }
    
    static final long EARLY_MS = 60_000L;
    static final long LEAD_MS = 5 * 60_000L;
    static final long AHEAD_MS = 10L * 86_400_000L;
    static final long LONG_MS = 2L * AHEAD_MS;
    static final long AGED_MS = 86_400_000L;
    /** 按账号稳定分散提前续期的抖动窗口（4 小时），避免同批登录账号在同一分钟扎堆刷新。 */
    static final long AHEAD_JITTER_MAX_MS = 4L * 3_600_000L;
    static final long AHEAD_RETRY_MS = 60_000L;
    static final long AHEAD_RETRY_MOST = 30 * 60_000L;
    static final String[] ROTATING_FIELDS={"access","token","refresh","expires","refreshExpiresAt","domain","tokenType"};
    private static final String CRLF=new String(new char[]{13,10});
    static final class Failure extends IOException {
        final boolean notSent;
        final int status;
        final int code;
        final boolean refreshRefused;
        /** 边缘明确返回瞬时限流/不可用（429/502/503 且非 12153/invalid_grant），可安全释放预登记并退避重试。 */
        final boolean transientEdgeRefusal;
        Failure(String kind,boolean notSent,int status){this(kind,notSent,status,0,status==401);}
        Failure(String kind,boolean notSent,int status,int code,boolean refreshRefused){
            this(kind,notSent,status,code,refreshRefused,!refreshRefused && (status==408 || status==429 || status==500 || status==502 || status==503 || status==504));
        }
        Failure(String kind,boolean notSent,int status,int code,boolean refreshRefused,boolean transientEdgeRefusal){
            super("WorkBuddy "+kind);
            this.notSent=notSent;
            this.status=status;
            this.code=code;
            this.refreshRefused=refreshRefused;
            this.transientEdgeRefusal=transientEdgeRefusal;
        }
    }
    interface Exchange { JSONObject refresh(String provider,JSONObject account) throws Exception; }
    private static final java.util.regex.Pattern CLOUD_HOSTED_DOMAIN = java.util.regex.Pattern.compile(
            "^[a-z0-9-]+\\.(?:sso\\.copilot\\.tencent\\.com|copilot\\.qq\\.com|sso\\.codebuddy\\.cn)$");
    private WorkBuddyAuth() {}
    static String origin(String provider) {
        if("workbuddy".equals(provider))return "https://copilot.tencent.com";
        if("workbuddy-ai".equals(provider))return "https://www.workbuddy.ai";
        throw new IllegalArgumentException("Unsupported WorkBuddy provider");
    }
    /** 对齐 opencode-workbuddy-auth 0.2.54 endpointOf：白名单内企业云托管域名定向刷新，iOA 与个人账号保持官方源站。 */
    static String refreshOrigin(String provider, JSONObject account) {
        String base = origin(provider);
        if (!"workbuddy".equals(provider) || account == null || "key".equals(account.optString("source", ""))) return base;
        String d = account.optString("domain", "").trim().toLowerCase(Locale.ROOT);
        // 官方 Linux 客户端由内置 CLI 刷新，主机是 www.workbuddy.cn（与 chat 同一主机）。
        if (WorkBuddyPolicy.CN_LINUX_IDENTITY
                && (d.isEmpty() || "www.workbuddy.cn".equals(d) || "www.codebuddy.cn".equals(d)))
            return "https://" + WorkBuddyPolicy.CN_LINUX_HOST;
        if (d.isEmpty() || "tencent.sso.copilot.tencent.com".equals(d) || "tencent.sso.codebuddy.cn".equals(d)) return base;
        return CLOUD_HOSTED_DOMAIN.matcher(d).matches() ? "https://" + d : base;
    }
    private static final String AUTH_TOKEN = "[!#$%&'*+.^_\\x60|~0-9A-Za-z-]+";
    private static final Pattern BEARER_CHALLENGE = Pattern.compile("(?i)\\s*Bearer[ \\t]+");
    private static final Pattern AUTH_PARAM = Pattern.compile(
            "\\s*(" + AUTH_TOKEN + ")\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*+)\"|(" + AUTH_TOKEN + "))\\s*(?:,|$)");

    static boolean bearerInvalidToken(String challenge) {
        return "invalid_token".equalsIgnoreCase(bearerError(challenge));
    }

    // null means an ambiguous or malformed challenge. An empty result allows a body-only error.
    private static String bearerError(String challenge) {
        if (challenge == null || challenge.length() > 4096) return null;
        Matcher scheme = BEARER_CHALLENGE.matcher(challenge);
        if (!scheme.lookingAt()) return null;
        Matcher param = AUTH_PARAM.matcher(challenge);
        String error = null;
        for (int start = scheme.end(); start < challenge.length(); start = param.end()) {
            if (!param.region(start, challenge.length()).lookingAt()) return null;
            if (!"error".equalsIgnoreCase(param.group(1))) continue;
            if (error != null) return null;
            error = param.group(2) == null ? param.group(3) : param.group(2);
        }
        return error == null ? "" : error;
    }

    private static boolean tokenError(String value) {
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "invalid_token": case "invalid token": case "token_expired": case "token expired":
            case "access token expired": case "invalid access token": case "access_token_expired":
                return true;
            default: return false;
        }
    }

    // Never search free text, challenge descriptions, or request IDs for a token error.
    static boolean isExplicitInvalidToken(String challenge, String body) {
        if (challenge != null && !challenge.trim().isEmpty()) {
            String error = bearerError(challenge);
            if (error == null) return false;
            if (!error.isEmpty()) return "invalid_token".equalsIgnoreCase(error);
        }
        if (body == null || body.length() > 65536) return false;
        if (tokenError(body)) return true;
        try {
            new BoundedStrictJson(body).run();
            JSONObject root = new JSONObject(body);
            JSONObject nested = root.optJSONObject("error");
            for (JSONObject part : new JSONObject[]{root,nested}) {
                if (part == null) continue;
                for (String key : new String[]{"error","code","type"}) {
                    String tag = part.optString(key,"").trim().toLowerCase(Locale.ROOT);
                    if ("insufficient_scope".equals(tag) || "permission_denied".equals(tag)
                            || "rate_limit_exceeded".equals(tag) || "insufficient_quota".equals(tag)) return false;
                }
            }
            if (nested == null && tokenError(root.optString("error",""))) return true;
            for (JSONObject part : new JSONObject[]{root,nested}) {
                if (part == null) continue;
                String code = part.optString("code","").trim();
                if ("12153".equals(code) || tokenError(code) || tokenError(part.optString("type",""))) return true;
                if (tokenError(part.optString("message","")) || tokenError(part.optString("msg",""))) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }
    static String providerOfOrigin(String url) {
        if("https://copilot.tencent.com".equals(url))return "workbuddy";
        if("https://www.workbuddy.ai".equals(url))return "workbuddy-ai";
        throw new IllegalArgumentException("Untrusted WorkBuddy login origin");
    }
    private static String text(JSONObject o,String key) {
        Object v=o.opt(key); String value=v instanceof String?(String)v:v instanceof Number?v.toString():"";
        if(!safe(value))throw new IllegalArgumentException("Invalid WorkBuddy response field");
        return value.trim();
    }
    private static boolean safe(String s){if(s.length()>16384)return false;for(int i=0;i<s.length();i++)if(s.charAt(i)<32||s.charAt(i)==127)return false;return true;}
    private static long normalizeEpochMs(long raw) {
        if (raw <= 0L) return 0L;
        if (raw < 10_000_000_000L && raw < Long.MAX_VALUE / 1000L) return raw * 1000L;
        return raw;
    }
    static JSONObject merge(JSONObject previous,JSONObject answer) throws IOException {
        JSONObject out=previous==null?new JSONObject():new JSONObject(previous.toString());
        String prevAccess=previous==null?"":previous.optString("access",previous.optString("token",""));
        String access=text(answer,"accessToken");if(access.isEmpty())access=text(answer,"access_token");if(access.isEmpty())access=text(answer,"token");
        if(access.isEmpty() || !safe(access))throw new Failure("invalid token response",false,0);
        boolean accessChanged=previous==null || !access.equals(prevAccess);
        out.put("access",access).put("token",access).put("type","oauth");
        String refresh=text(answer,"refreshToken");if(refresh.isEmpty())refresh=text(answer,"refresh_token");
        if(!refresh.isEmpty()){if(!safe(refresh))throw new Failure("invalid refresh response",false,0);out.put("refresh",refresh);}
        long now=System.currentTimeMillis();
        boolean hasAccessExpiry=false,hasRefreshExpiry=false;
        for(String[] fields:new String[][]{{"expiresAt","expiresIn","expires"},{"refreshExpiresAt","refreshExpiresIn","refreshExpiresAt"}}){
            long at=normalizeEpochMs(answer.optLong(fields[0],0)),seconds=answer.optLong(fields[1],0);
            if(at>0){
                out.put(fields[2],at);
                if("expires".equals(fields[2]))hasAccessExpiry=true;
                if("refreshExpiresAt".equals(fields[2]))hasRefreshExpiry=true;
            }
            else if(seconds>0 && seconds<(Long.MAX_VALUE-now)/1000){
                out.put(fields[2],now+seconds*1000);
                if("expires".equals(fields[2]))hasAccessExpiry=true;
                if("refreshExpiresAt".equals(fields[2]))hasRefreshExpiry=true;
            }
        }
        if(!refresh.isEmpty() && !hasRefreshExpiry){
            long refreshExp=jwtClaimSeconds(refresh,"exp");
            if(refreshExp>0 && refreshExp<Long.MAX_VALUE/1000L) out.put("refreshExpiresAt",refreshExp*1000L);
            else if (previous == null || !refresh.equals(previous.optString("refresh", ""))) out.remove("refreshExpiresAt");
        }
        for(String field:new String[]{"domain","tokenType"}){String v=text(answer,field);if(!v.isEmpty()){if(!safe(v))throw new Failure("invalid account response",false,0);out.put(field,v);}}
        if(!hasAccessExpiry && (accessChanged || !out.has("expires"))){
            long exp=jwtClaimSeconds(access,"exp");
            if(exp>0 && exp<Long.MAX_VALUE/1000L) out.put("expires",exp*1000L);
            else if(accessChanged) out.remove("expires");
        }
        return out;
    }
    static JSONObject jwtClaims(String token){
        if(token==null || token.isEmpty())return null;
        try{
            String[] parts=token.split("[.]");
            if(parts.length<2 || parts[1].isEmpty())return null;
            String p=parts[1].replace('-','+').replace('_','/');
            while(p.length()%4!=0)p+="=";
            byte[] decoded=decode64(p);
            return new JSONObject(new String(decoded,StandardCharsets.UTF_8));
        }catch(Exception ignored){return null;}
    }
    private static long jwtClaimSeconds(String token,String claim){
        JSONObject claims=jwtClaims(token);
        return claims==null?0L:claims.optLong(claim,0L);
    }
    static boolean isRefreshable(JSONObject account,long now){
        if(account==null)return false;
        String refresh=account.optString("refresh","").trim();
        if(refresh.isEmpty() || !safe(refresh))return false;
        long refreshExpiresAt=account.optLong("refreshExpiresAt",0L);
        return !(refreshExpiresAt>0L && now>=refreshExpiresAt);
    }
    static boolean isAccessUsable(JSONObject account,long now){
        if(account==null)return false;
        String access=account.optString("access","");
        if(access.isEmpty())access=account.optString("token","");
        if(access.isEmpty())return false;
        long expires=account.optLong("expires",0L);
        return expires<=0L || now<expires-EARLY_MS;
    }
    static long accessLifetimeMs(JSONObject account){
        if(account==null)return 0L;
        String access=account.optString("access","");
        if(access.isEmpty())access=account.optString("token","");
        JSONObject claims=jwtClaims(access);
        if(claims==null)return 0L;
        long iat=claims.optLong("iat",0L), exp=claims.optLong("exp",0L);
        if(iat<=0L || exp<=iat || exp-iat>Long.MAX_VALUE/1000L)return 0L;
        return (exp-iat)*1000L;
    }
    static long accessIssuedAtMs(JSONObject account){
        if(account==null)return 0L;
        String access=account.optString("access","");
        if(access.isEmpty())access=account.optString("token","");
        long iat=jwtClaimSeconds(access,"iat");
        return iat>0L && iat<Long.MAX_VALUE/1000L?iat*1000L:0L;
    }
    static long accessAgeMs(JSONObject account,long now){
        long iatMs=accessIssuedAtMs(account);
        return iatMs>0L?Math.max(0L,now-iatMs):0L;
    }
    /** 基于账号稳定身份生成 [0, AHEAD_JITTER_MAX_MS) 内的确定性抖动，前后台判定完全一致。 */
    static long aheadJitterMs(JSONObject account){
        if(account==null)return 0L;
        String key=account.optString("id","").trim();
        if(key.isEmpty())key=account.optString("uid","").trim();
        if(key.isEmpty())key=account.optString("name","").trim();
        if(key.isEmpty())return 0L;
        try{
            byte[] h=MessageDigest.getInstance("SHA-256").digest(("workbuddy-ahead-jitter:" + key).getBytes(StandardCharsets.UTF_8));
            long v=0L;
            for(int i=0;i<8;i++)v=(v<<8)|(h[i]&0xFFL);
            v&=Long.MAX_VALUE;
            return v%AHEAD_JITTER_MAX_MS;
        }catch(Exception fallback){
            return Math.floorMod((long)key.hashCode(),AHEAD_JITTER_MAX_MS);
        }
    }
    static boolean needsAheadRenewal(JSONObject account,long now){
        if(!isRefreshable(account,now))return false;
        long expires=account.optLong("expires",0L);
        long left=expires-now;
        long jitter=aheadJitterMs(account);
        long aheadWindow=AHEAD_MS+jitter;
        long agedThreshold=Math.max(LEAD_MS,AGED_MS-jitter);
        return left>0L && accessLifetimeMs(account)>=LONG_MS
                && (left<=aheadWindow || accessAgeMs(account,now)>=agedThreshold);
    }
    /**
     * 后台定时保活（TokenMaintenance）的续期截止时间：
     * 长寿命凭据（>= 20 天）仅在距到期 <= 10 天（AHEAD_MS + 抖动）时由后台兜底续期，
     * 避免手机夜间休眠期间每 20–24 小时把全池账号拉出来批量撞网；
     * 前台活跃使用时仍由 {@link #needsAheadRenewal} 按 24h 滚动续期。
     */
    static long scheduledDeadlineMs(JSONObject account,long now){
        if(!isRefreshable(account,now))return Long.MAX_VALUE;
        long expires=account.optLong("expires",0L);
        if(expires<=0L)return Long.MAX_VALUE;
        long life=accessLifetimeMs(account);
        if(life>=LONG_MS){
            long jitter=aheadJitterMs(account);
            return expires-(AHEAD_MS+jitter);
        }
        long lead=(life<=0L || life>LEAD_MS)?LEAD_MS:EARLY_MS;
        return expires-lead;
    }
    static boolean tokensChanged(JSONObject before,JSONObject after){
        if(before==null || after==null)return true;
        for(String k:new String[]{"access","refresh","domain","tokenType"}){
            if(!before.optString(k,"").equals(after.optString(k,"")))return true;
        }
        return false;
    }
    private static byte[] decode64(String value)throws Exception {
        // Existing Android-compatible decoder; no java.util.Base64 API26 dependency.
        Class<?> base=Class.forName("android.util.Base64");
        try{return (byte[])base.getMethod("decode",String.class,int.class).invoke(null,value,0);}catch(Exception stub){
            return (byte[])Class.forName("java.util.Base64$Decoder").getMethod("decode",String.class)
                    .invoke(Class.forName("java.util.Base64").getMethod("getDecoder").invoke(null),value);
        }
    }
    static JSONObject loginAccount(String provider,JSONObject answer,String name) throws IOException {
        JSONObject out=merge(null,answer);out.put("name",name).put("enabled",true);
        if(!out.has("domain"))out.put("domain",URI.create(origin(provider)).getHost());
        applyIdentity(out,answer);
        return out;
    }
    static void applyIdentity(JSONObject account,JSONObject identity)throws IOException {
        WorkBuddyLogin.enterpriseValue(identity);
        for(String key:new String[]{"uid","enterpriseId","enterpriseName","email","nickname"}){
            String value=text(identity,key);if(!value.isEmpty()){if(!safe(value))throw new IOException("Invalid WorkBuddy identity");account.put(key,value);}
        }
        String phone=text(identity,"phoneNumber");
        if(!phone.isEmpty() && safe(phone) && account.optString("phone","").isEmpty()) account.put("phone",phone);
        if(account.optString("uid","").isEmpty()){String id=text(identity,"userId");if(!id.isEmpty()&&safe(id))account.put("uid",id);}
    }
    static JSONObject refreshCandidate(String provider,JSONObject account)throws Exception {
        return refreshCandidate(provider,account,WorkBuddyAuth::exchange);
    }
    static JSONObject refreshCandidate(String provider,JSONObject account,Exchange exchange)throws Exception {
        JSONObject snapshot=new JSONObject(account.toString());
        String refresh=snapshot.optString("refresh","");
        if(refresh.isEmpty() || !safe(refresh) || (snapshot.optLong("refreshExpiresAt",0)>0 && System.currentTimeMillis()>=snapshot.optLong("refreshExpiresAt",0)))
            throw new Failure("refresh unavailable; sign in again",true,401,0,false,false);
        JSONObject candidate=merge(snapshot,exchange.refresh(provider,snapshot));
        // A token answer must never silently change the selected owner or slot.
        return candidate;
    }
    static boolean definitelyNotSent(Throwable failure){return failure instanceof Failure&&((Failure)failure).notSent;}
    static Map<String,String> refreshHeaders(String host,JSONObject account)throws IOException {
        boolean ai="www.workbuddy.ai".equalsIgnoreCase(host);
        boolean linux=!ai && WorkBuddyPolicy.CN_LINUX_IDENTITY;
        Map<String,String> headers=new LinkedHashMap<>();
        headers.put("Host",host);
        headers.put("Connection","close");
        headers.put("Content-Type","application/json");
        headers.put("Accept","application/json, text/plain, */*");
        headers.put("Accept-Encoding","identity");
        headers.put("User-Agent",linux?WorkBuddyPolicy.CN_LINUX_UA:WorkBuddyPolicy.daemonUserAgent(ai));
        headers.put("Content-Length","2");
        headers.put("X-Request-ID",UUID.randomUUID().toString().replace("-",""));
        headers.put("X-Requested-With","XMLHttpRequest");
        headers.put("X-Product","SaaS");
        String access=account==null?"":account.optString("access",account.optString("token","")).trim();
        if(!access.isEmpty()&&safe(access))headers.put("Authorization","Bearer "+access);
        String uid=account==null?"":account.optString("uid","").trim();
        if(!uid.isEmpty()&&safe(uid))headers.put("X-User-Id",uid);
        headers.put("X-Refresh-Token",account.optString("refresh"));
        headers.put("X-Auth-Refresh-Source","plugin");
        String domain=account==null?"":account.optString("domain","").trim();
        headers.put("X-Domain",ai?"www.workbuddy.ai":(domain.isEmpty()?"www.workbuddy.cn":domain));
        headers.put("X-Client-Version",linux?WorkBuddyPolicy.CN_LINUX_APP:WorkBuddyPolicy.app(ai));
        headers.put("X-Client-Platform",linux?"linux":WorkBuddyPolicy.CLIENT_PLATFORM);
        headers.put("X-Client-Product",ai?"workbuddy-ai":"WorkBuddy");
        if(!ai) {
            String dev=WorkBuddyPolicy.deviceToken(account);
            if(!dev.isEmpty()) headers.put("X-Device-Token",dev);
            else if(linux) headers.put("X-Device-Token-Error",WorkBuddyPolicy.CN_LINUX_DEVICE_ERROR);
        }
        String enterprise=WorkBuddyLogin.enterpriseValue(account);
        if(!enterprise.isEmpty()){headers.put("X-Enterprise-Id",enterprise);headers.put("X-Tenant-Id",enterprise);}
        if(linux) return headers; // 官方 Linux CLI 刷新不带 trace 头族。
        String trace=UUID.randomUUID().toString().replace("-",""),span=trace.substring(0,16);
        headers.put("X-Trace-ID",trace);
        headers.put("X-B3-TraceId",trace);
        headers.put("X-B3-SpanId",span);
        headers.put("X-B3-Sampled","1");
        headers.put("b3",trace+"-"+span+"-1-");
        return headers;
    }
    // Only a specific denial invalidates a CN grant. Ignore arbitrary descriptions and request IDs.
    static Failure refreshDenial(String provider,int status,JSONObject envelope) {
        int code=envelope==null?0:envelope.optInt("code",0);
        boolean cn="workbuddy".equals(provider);
        boolean revoked=code==12153 || (!cn && status==401);
        if(envelope!=null){
            String msg=envelope.optString("msg","")+" "+envelope.optString("message","");
            if(!cn) revoked |= "invalid_grant".equalsIgnoreCase(envelope.optString("error",""))
                    || msg.toLowerCase(Locale.ROOT).contains("invalid_grant");
            else for(JSONObject item:new JSONObject[]{envelope,envelope.optJSONObject("error")}){
                if(item==null)continue;
                if("12153".equals(item.optString("code","").trim())) {code=12153;revoked=true;}
                for(String key:new String[]{"error","code","type","message","msg","error_description"}){
                    Object raw=item.opt(key);
                    if(!(raw instanceof String))continue;
                    String value=((String)raw).trim().toLowerCase(Locale.ROOT);
                    if(value.matches("(?:refresh token failed:.*?\\b)?invalid_grant(?:\\s*:.*)?")
                            || (status==401 && value.matches("(?:refresh token failed:.*?\\b)?refresh token revoked(?:\\s*\\(http 401\\))?")))
                        revoked=true;
                }
            }
        }
        if(cn && status==401 && !revoked)
            return new Failure("refresh HTTP 401",false,status,code,false,true);
        return new Failure("refresh HTTP "+status+(code!=0?" code "+code:""),false,status,code,revoked);
    }
    private static JSONObject exchange(String provider,JSONObject account)throws Exception {
        URI u=URI.create(refreshOrigin(provider,account));Socket raw=null;SSLSocket tls=null;boolean sent=false;int status=0;
        long deadline=System.nanoTime()+30000000000L;
        try{
            raw=NetworkPolicy.capture().connectTunnel(u.getHost(),443,10000,15000);
            tls=(SSLSocket)((SSLSocketFactory)SSLSocketFactory.getDefault()).createSocket(raw,u.getHost(),443,true);
            SSLParameters parameters=tls.getSSLParameters();parameters.setEndpointIdentificationAlgorithm("HTTPS");tls.setSSLParameters(parameters);tls.setSoTimeout(15000);tls.startHandshake();
            String path="/v2/plugin/auth/token/refresh";
            Map<String,String> headers=refreshHeaders(u.getHost(),account);
            StringBuilder request=new StringBuilder("POST ").append(path).append(" HTTP/1.1").append(CRLF);
            for(Map.Entry<String,String> h:headers.entrySet()){if(!safe(h.getValue()))throw new Failure("invalid refresh headers",true,0);request.append(h.getKey()).append(": ").append(h.getValue()).append(CRLF);}
            request.append(CRLF).append("{}");if(request.length()>65536)throw new Failure("refresh headers too large",true,0);
            // The refresh credential is in the headers, so mark before the first write.
            sent=true;OutputStream out=tls.getOutputStream();out.write(request.toString().getBytes(StandardCharsets.UTF_8));out.flush();
            InputStream in=new BufferedInputStream(tls.getInputStream());String first=line(in,tls,deadline);String[] parts=first.split(" ",3);if(parts.length<2)throw new IOException("Invalid status");status=Integer.parseInt(parts[1]);
            Map<String,String> response=new HashMap<>();int total=first.length();
            while(true){String l=line(in,tls,deadline);total+=l.length();if(total>65536)throw new IOException("Headers too large");if(l.isEmpty())break;int colon=l.indexOf(':');if(colon>0)response.put(l.substring(0,colon).toLowerCase(Locale.ROOT),l.substring(colon+1).trim());}
            ByteArrayOutputStream body=new ByteArrayOutputStream();
            if("chunked".equalsIgnoreCase(response.get("transfer-encoding"))){
                while(true){String n=line(in,tls,deadline);int semi=n.indexOf(';');int size=Integer.parseInt(semi<0?n:n.substring(0,semi),16);if(size<0||size>2097152-body.size())throw new IOException("Body too large");if(size==0){while(!line(in,tls,deadline).isEmpty()){}break;}readExact(in,tls,deadline,body,size);if(!line(in,tls,deadline).isEmpty())throw new IOException("Invalid chunk");}
            }else if(response.containsKey("content-length")){
                long length=Long.parseLong(response.get("content-length"));if(length<0||length>2097152)throw new IOException("Body too large");readExact(in,tls,deadline,body,(int)length);
            }else{byte[] b=new byte[4096];int n;while(true){timeout(tls,deadline);n=in.read(b);if(n<0)break;if(body.size()+n>2097152)throw new IOException("Body too large");body.write(b,0,n);}}
            String rawBody=new String(body.toByteArray(),StandardCharsets.UTF_8);
            JSONObject envelope=null;
            try{if(!rawBody.trim().isEmpty())envelope=new JSONObject(rawBody);}catch(Exception ignored){}
            Failure denial=refreshDenial(provider,status,envelope);
            if(status<200||status>=300)throw denial;
            if(envelope==null)throw new Failure("invalid refresh JSON",false,status,0,false);
            Object code=envelope.opt("code");
            if(denial.refreshRefused || (code!=null && code!=JSONObject.NULL && !"0".equals(String.valueOf(code)))) throw denial;
            JSONObject data=envelope.optJSONObject("data");return data==null?envelope:data;
        }catch(Exception failure){if(failure instanceof Failure)throw failure;throw new Failure(sent?"refresh result unknown; sign in again":"refresh not sent",!sent,status,0,false,false);}
        finally{if(tls!=null)try{tls.close();}catch(Exception ignored){}else if(raw!=null)try{raw.close();}catch(Exception ignored){}}
    }
    private static void timeout(Socket socket,long deadline)throws IOException {long remaining=(deadline-System.nanoTime())/1000000;if(remaining<=0)throw new SocketTimeoutException("Refresh deadline");socket.setSoTimeout((int)Math.max(1,Math.min(15000,remaining)));}
    private static String line(InputStream in,Socket socket,long deadline)throws IOException {
        ByteArrayOutputStream b=new ByteArrayOutputStream();int previous=-1;
        while(b.size()<65536){timeout(socket,deadline);int c=in.read();if(c<0)throw new EOFException();if(previous==13&&c==10){byte[] bytes=b.toByteArray();return new String(bytes,0,bytes.length-1,StandardCharsets.US_ASCII);}b.write(c);previous=c;}
        throw new IOException("Line too large");
    }
    private static void readExact(InputStream in,Socket socket,long deadline,ByteArrayOutputStream out,int n)throws IOException {byte[] b=new byte[4096];while(n>0){timeout(socket,deadline);int got=in.read(b,0,Math.min(b.length,n));if(got<=0)throw new EOFException();out.write(b,0,got);n-=got;}}
}
