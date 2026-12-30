package com.gaeul.allin;

import com.gaeul.allin.json.*;
import java.io.*;
import java.net.*;
import java.util.*;

/** Real WorkBuddy native transport with synthetic accounts; no production accounts or endpoints. */
public final class WorkBuddyConversationHttpTest {
    static int checks;
    static void check(boolean ok,String reason){checks++;if(!ok)throw new AssertionError(reason);}
    static String key(String account){return "ck_synthetic_session_"+account;}
    static JSONObject config(String mode) {
        JSONObject config=WorkBuddyNativeGatewayHttpTest.config("workbuddy","openai","https://copilot.tencent.com/v2","claude-opus-5.5");
        String incarnation=UUID.randomUUID().toString();
        JSONArray accounts=new JSONArray();for(String id:new String[]{"A","B","C","D"})accounts.put(new JSONObject().put("id",id+"-"+incarnation).put("uid",id).put("token",key(id)).put("type","api").put("enabled",true));
        JSONObject provider=config.getJSONArray("providers").getJSONObject(0);
        provider.put("accounts",accounts).put("keys",new JSONArray()).put("accountRouting",mode);
        config.getJSONObject("failover").put("maxTargets",3).put("maxAttempts",8);
        return config;
    }
    static String post(int port,String path,String conversation,boolean stream,boolean tools,boolean metadata)throws Exception {
        JSONObject input;
        if(path.endsWith("messages"))input=WorkBuddyNativeGatewayHttpTest.anthropic(stream);
        else if(path.endsWith("responses"))input=new JSONObject().put("model","workbuddy/claude-opus-5.5").put("stream",stream).put("max_output_tokens",2048)
                .put("input",new JSONArray().put(new JSONObject().put("role","user").put("content","controlled session test")));
        else input=WorkBuddyNativeGatewayHttpTest.chat(stream);
        if(tools && !path.endsWith("responses")) {
            if(path.endsWith("messages")) {
                input.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content",new JSONArray().put(new JSONObject().put("type","tool_use").put("id","toolu_native").put("name","Read").put("input",new JSONObject().put("path","fixture")))))
                        .put(new JSONObject().put("role","user").put("content",new JSONArray().put(new JSONObject().put("type","tool_result").put("tool_use_id","toolu_native").put("content","9193"))));
            } else {
                input.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content",JSONObject.NULL).put("tool_calls",new JSONArray().put(new JSONObject().put("id","toolu_native").put("type","function").put("function",new JSONObject().put("name","Read").put("arguments","{\"path\":\"fixture\"}")))))
                        .put(new JSONObject().put("role","tool").put("tool_call_id","toolu_native").put("content","9193"));
            }
        }
        if(metadata)input.put("metadata",new JSONObject().put("user_id",new JSONObject().put("session_id",conversation).toString()));
        HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+port+path).openConnection();connection.setConnectTimeout(3000);connection.setReadTimeout(15000);
        connection.setRequestMethod("POST");connection.setDoOutput(true);connection.setRequestProperty("Content-Type","application/json");connection.setRequestProperty("Authorization","Bearer gateway-fixture");
        if(!metadata)connection.setRequestProperty("session-id",conversation);
        try(OutputStream out=connection.getOutputStream()){out.write(input.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));}
        int status=connection.getResponseCode();String body=ResponsesGatewayOfflineTest.read(status<400?connection.getInputStream():connection.getErrorStream());connection.disconnect();
        check(status==200,"WorkBuddy "+path+" status "+status+" "+body);return body;
    }
    static void run(String path,boolean stream,String mode,boolean metadata)throws Exception {
        Map<String,Integer> hits=new HashMap<>();Set<String> limited=new HashSet<>(Arrays.asList(key("A"),key("B")));
        try(WorkBuddyNativeGatewayHttpTest.MockUpstream upstream=new WorkBuddyNativeGatewayHttpTest.MockUpstream((request,count)->{
            String used=request.headers.get("X-API-Key");hits.put(used,hits.getOrDefault(used,0)+1);
            if(limited.contains(used))return new WorkBuddyNativeGatewayHttpTest.Reply(429,"application/json","{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"synthetic account limited\"}}");
            return new WorkBuddyNativeGatewayHttpTest.Reply(200,"text/event-stream",WorkBuddyNativeGatewayHttpTest.BASE);
        });WorkBuddyNativeGatewayHttpTest.GatewayHarness gateway=new WorkBuddyNativeGatewayHttpTest.GatewayHarness(config(mode),upstream)) {
            post(gateway.port(),path,"workbuddy-session",stream,false,metadata);
            check(hits.getOrDefault(key("A"),0)==1&&hits.getOrDefault(key("B"),0)==1&&hits.getOrDefault(key("C"),0)==1,"native WorkBuddy A/B rejected then C succeeds");
            for(int i=0;i<4;i++)post(gateway.port(),path,"workbuddy-session",stream,true,metadata);
            check(hits.getOrDefault(key("A"),0)==1&&hits.getOrDefault(key("B"),0)==1&&hits.getOrDefault(key("C"),0)==5&&hits.getOrDefault(key("D"),0)==0,"native WorkBuddy续聊工具实际只发C "+path+" "+mode);
            limited.add(key("C"));post(gateway.port(),path,"workbuddy-session",stream,false,metadata);
            int c=hits.getOrDefault(key("C"),0);post(gateway.port(),path,"workbuddy-session",stream,true,metadata);
            check(hits.getOrDefault(key("A"),0)==1&&hits.getOrDefault(key("B"),0)==1&&hits.getOrDefault(key("C"),0)==c&&hits.getOrDefault(key("D"),0)==2,"native WorkBuddy限制后重新绑定D "+path+" "+mode);
            check(upstream.requests.stream().allMatch(request->"/v1/messages".equals(request.path)),"real native WorkBuddy endpoint used, not generic chat mock");
        }
    }
    private static void withoutIdentity(String model, int status, String refusal, boolean expectFallback,
                                        boolean enabled, int maxAttempts) throws Exception {
        JSONObject cfg = config("rotate");
        JSONObject provider = cfg.getJSONArray("providers").getJSONObject(0);
        JSONArray pool = provider.getJSONArray("accounts");
        provider.put("accounts", new JSONArray().put(pool.getJSONObject(0)).put(pool.getJSONObject(1)));
        provider.put("models", new JSONArray().put(model));
        cfg.getJSONObject("failover").put("enabled", enabled).put("maxAttempts", maxAttempts);
        boolean nativePath = model.startsWith("claude-");
        try (WorkBuddyNativeGatewayHttpTest.MockUpstream upstream = new WorkBuddyNativeGatewayHttpTest.MockUpstream((request, count) -> {
            String credential = request.headers.get(nativePath ? "X-API-Key" : "Authorization");
            if (key("A").equals(credential) || ("Bearer " + key("A")).equals(credential)) {
                if (status == 0) return WorkBuddyNativeGatewayHttpTest.Reply.disconnect();
                return new WorkBuddyNativeGatewayHttpTest.Reply(status, "application/json", refusal);
            }
            return new WorkBuddyNativeGatewayHttpTest.Reply(200, "text/event-stream", nativePath
                    ? WorkBuddyNativeGatewayHttpTest.BASE : DeepSeekHarnessGatewayHttpTest.sse());
        }); WorkBuddyNativeGatewayHttpTest.GatewayHarness gateway = new WorkBuddyNativeGatewayHttpTest.GatewayHarness(cfg, upstream)) {
            JSONObject payload = new JSONObject().put("model", "workbuddy/" + model).put("stream", false)
                    .put("max_tokens", 2048).put("messages", new JSONArray().put(new JSONObject()
                            .put("role", "user").put("content", "standalone test request")));
            WorkBuddyNativeGatewayHttpTest.Result response = WorkBuddyNativeGatewayHttpTest.post(
                    gateway.port(), "/v1/chat/completions", payload, null);
            String label = model + " status=" + status + " enabled=" + enabled + " budget=" + maxAttempts;
            check((expectFallback ? response.status == 200 : response.status >= 400)
                    && upstream.requests.size() == (expectFallback ? 2 : 1),
                    label + " returned HTTP " + response.status + " with " + upstream.requests.size() + " sends");
            if (expectFallback) {
                for (int i = 0; i < 2; i++) {
                    String expected = key(i == 0 ? "A" : "B");
                    String actual = upstream.requests.get(i).headers.get(nativePath ? "X-API-Key" : "Authorization");
                    check((nativePath ? expected : "Bearer " + expected).equals(actual), label + " account order " + i);
                }
                for (int turn = 0; turn < 2; turn++) {
                    response = WorkBuddyNativeGatewayHttpTest.post(gateway.port(), "/v1/chat/completions", payload, null);
                    String actual = upstream.requests.get(2 + turn).headers.get(nativePath ? "X-API-Key" : "Authorization");
                    check(response.status == 200 && upstream.requests.size() == 3 + turn
                            && (nativePath ? key("B") : "Bearer " + key("B")).equals(actual),
                            label + " skips cooling account on subsequent request " + turn);
                }
            }
        }
    }

    private static void accountRefusalsWithoutIdentity() throws Exception {
        String standard = "{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"account rate limited\"}}";
        for (String model : new String[]{"claude-opus-5.5", "glm-5"}) {
            withoutIdentity(model, 429, standard, true, true, 8);
            withoutIdentity(model, 429, "{\"code\":\"requests_rate_limited\",\"msg\":\"try later\"}", true, true, 8);
            withoutIdentity(model, 401, "", true, true, 8);
            withoutIdentity(model, 401, "", false, false, 8);
            withoutIdentity(model, 401, "", false, true, 1);
            withoutIdentity(model, 402, "{\"code\":14018,\"msg\":\"credits exhausted\"}", true, true, 8);
            withoutIdentity(model, 429, "{\"error\":{\"data\":{\"msg\":\"额度已用尽，请访问以下链接，购买加量包以获取更多额度：https://www.codebuddy.cn/profile/usage \",\"code\":14018,\"requestId\":\"95609ab2\"},\"request_id\":\"95609ab2\"}}", true, true, 8);
            withoutIdentity(model, 429, "{\"error\":{\"data\":{\"code\":6004,\"msg\":\"限流\"}}}", true, true, 8);
            withoutIdentity(model, 429, "{\"error\":{\"message\":\"ambiguous refusal\"}}", true, true, 8);
            withoutIdentity(model, 500, standard, false, true, 8);
            withoutIdentity(model, 429, standard, false, false, 8);
            withoutIdentity(model, 429, standard, false, true, 1);
        }
        withoutIdentity("glm-5", 0, "", false, true, 8);
        withoutIdentity("claude-opus-5.5", 0, "", false, true, 8);
    }

    private static void boundAuth(String variant,boolean stream) throws Exception {
        String model="deepseek-v4.1-flash";
        boolean ai=variant.equals("ai-ok"), twice=variant.equals("twice");
        String site=ai?"workbuddy-ai":"workbuddy";
        JSONObject cfg=VendorPolicyGatewayHttpTest.config(VendorPolicyGatewayHttpTest.provider(
                site,"openai",ai?"https://www.workbuddy.ai/v2":"https://copilot.tencent.com/v2",model));
        JSONObject provider=cfg.getJSONArray("providers").getJSONObject(0);
        JSONArray pool=new JSONArray();
        for(String id:new String[]{"A","B"})pool.put(MultiAccountGatewayOfflineTest.account(
                id+UUID.randomUUID(), "owner"+id,"fixture"+id).put("domain",ai?"www.workbuddy.ai":"www.workbuddy.cn")
                .put("type","oauth").put("refreshExpiresAt",System.currentTimeMillis()+86400000));
        provider.put("accountRouting","pace").put("keys",new JSONArray()).put("accounts",pool);
        StringBuilder sends=new StringBuilder();
        String[] rejected={null};
        java.util.concurrent.atomic.AtomicInteger renew=new java.util.concurrent.atomic.AtomicInteger();
        boolean refreshOk=ai || variant.equals("refresh-ok") || variant.equals("bare-ok"), all=variant.equals("all");
        boolean bound=!variant.startsWith("fresh");
        try(VendorPolicyGatewayHttpTest.Upstream up=new VendorPolicyGatewayHttpTest.Upstream((r,n)->{
            if(!r.path.equals("/v2/chat/completions"))return new VendorPolicyGatewayHttpTest.Reply(200,"application/json","{}");
            String k=r.headers.get("Authorization");
            if(rejected[0]==null)rejected[0]=k;
            boolean bad=rejected[0].equals(k);
            sends.append("Bearer refreshed".equals(k)?"R":bad?"A":"B");
            if((bound && sends.length()==1) || (!bad && !all && !(twice && "Bearer refreshed".equals(k))))
                return new VendorPolicyGatewayHttpTest.Reply(200,"text/event-stream",VendorPolicyGatewayHttpTest.SSE);
            VendorPolicyGatewayHttpTest.Reply reply=new VendorPolicyGatewayHttpTest.Reply(401,"application/json","");
            if(variant.contains("html")){reply.type="text/html";reply.body="<html>unauthorized</html>";}
            if(variant.equals("json"))reply.body="{\"error\":{\"message\":\"unauthorized\"}}";
            if(variant.equals("sse")){reply.type="text/event-stream";reply.body="data: error";}
            if(variant.equals("short")){reply.body="{}";reply.truncated(15);}
            if(variant.startsWith("refresh"))reply.invalidBearer();
            return reply;
        });VendorPolicyGatewayHttpTest.Gateway gw=new VendorPolicyGatewayHttpTest.Gateway(cfg,up,false)){
            gw.gateway.setTokenRefreshForTests((snapshot,force)->{
                renew.incrementAndGet();
                if(refreshOk || twice)return WorkBuddyAuth.merge(snapshot,new JSONObject().put("accessToken","refreshed")
                        .put("refreshToken","new-refresh").put("expiresIn",3600));
                throw WorkBuddyAuth.refreshDenial("workbuddy",401,new JSONObject().put("code",12153));
            });
            String session=bound?"stable-session":null;
            for(int i=0;i<(bound?4:3);i++){
                VendorPolicyGatewayHttpTest.Result r=VendorPolicyGatewayHttpTest.post(gw,"/v1/chat/completions",
                        VendorPolicyGatewayHttpTest.body(site+"/"+model,stream),session);
                int want=all?(i==0?200:(i==1?401:429)):200;
                check(r.status==want,variant+" turn "+i+" got "+r.status+" sends="+sends);
            }
            // 关闭 401 强制续期后，失效账号直接换号，不再触发刷新。
            String expected=all?"AAB":bound?"AABBB":"ABBB";
            check(expected.equals(sends.toString()),variant+" expected "+expected+" got "+sends);
            check(renew.get()==0,variant+" refresh count "+renew.get());
        }
    }

    private static void setField(Object target,String name,Object value) throws Exception {
        java.lang.reflect.Field f=target.getClass().getDeclaredField(name);
        f.setAccessible(true);f.set(target,value);
    }

    private static void authBoundaries() throws Exception {
        Class<?> route=Class.forName(GatewayServer.class.getName()+"$RouteTarget");
        Class<?> attempt=Class.forName(GatewayServer.class.getName()+"$Attempt");
        java.lang.reflect.Constructor<?> rc=route.getDeclaredConstructor(),ac=attempt.getDeclaredConstructor();
        rc.setAccessible(true);ac.setAccessible(true);
        Object t=rc.newInstance(),a=ac.newInstance();
        JSONObject account=new JSONObject().put("id","fixture-id").put("access","fixture-old");
        setField(t,"account",account);
        setField(t,"providerId","workbuddy");
        setField(t,"baseUrl","https://copilot.tencent.com/v2");
        setField(a,"status",401);
        setField(a,"sent",true);
        java.lang.reflect.Method allowed=GatewayServer.class.getDeclaredMethod("workBuddyAuthRejection",route,RequestContext.class,attempt);
        allowed.setAccessible(true);
        try(RequestContext ctx=new RequestContext("chat",NetworkPolicy.capture(),30000)){
            check((boolean)allowed.invoke(null,t,ctx,a),"known upstream 401");
            for(String flag:new String[]{"executionUnknown","localRejection","protocolFailure","redirected"}){
                setField(a,flag,true);
                check(!(boolean)allowed.invoke(null,t,ctx,a),"terminal "+flag);
                setField(a,flag,false);
            }
            ctx.businessWritten();
            check(!(boolean)allowed.invoke(null,t,ctx,a),"never resend after business output");
        }
        GatewayServer gateway=RoutingSetupOfflineTest.server(config("pace"));
        try {
            setField(a,"workBuddyAuthRejected",true);
            MultiAccountGatewayOfflineTest.invoke(gateway,"rememberAccountRefusal",new Class[]{route,attempt},t,a);
            long wait=(Long)MultiAccountGatewayOfflineTest.invoke(gateway,"workBuddyAuthWait",new Class[]{route},t);
            check(wait>25000 && wait<=30000,"bounded auth cooldown");
            account.put("access","fixture-new");
            check((Long)MultiAccountGatewayOfflineTest.invoke(gateway,"workBuddyAuthWait",new Class[]{route},t)==0L,"new login is eligible");
            account.put("access","fixture-old");
            java.lang.reflect.Field field=GatewayServer.class.getDeclaredField("conversationRefusals");
            field.setAccessible(true);
            @SuppressWarnings("unchecked") Map<String,Long> holds=(Map<String,Long>)field.get(gateway);
            holds.replaceAll((k,v)->System.currentTimeMillis()-1);
            check((Long)MultiAccountGatewayOfflineTest.invoke(gateway,"workBuddyAuthWait",new Class[]{route},t)==0L && holds.isEmpty(),"expiry releases account");
        } finally { gateway.stop(); }
    }

    public static void main(String[] args)throws Exception {
        authBoundaries();
        accountRefusalsWithoutIdentity();
        for(boolean stream:new boolean[]{false,true})
            for(String variant:new String[]{"fresh-empty","fresh-html","empty","html","json","sse","short","bare-ok","ai-ok","twice","refresh-ok","refresh-fail","all"})
                boundAuth(variant,stream);
        for(String mode:new String[]{"rotate","usage","pace"})for(String path:new String[]{"/v1/chat/completions","/v1/messages","/v1/responses"})for(boolean stream:new boolean[]{false,true})run(path,stream,mode,path.endsWith("messages"));
        System.out.println("WorkBuddyConversationHttpTest PASS: "+checks+" checks; native upstream account sends counted");
    }
}
