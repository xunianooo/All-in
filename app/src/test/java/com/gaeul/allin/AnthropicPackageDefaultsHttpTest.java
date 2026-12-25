package com.gaeul.allin;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
public final class AnthropicPackageDefaultsHttpTest {
    static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}

    static final int CLIENT=7333, CATALOG=8192, GUARD=12000, FALLBACK=16384;
    static final String ZCODE_MODEL="glm-9-unknown";
    static final String ZCODE_BUILTIN_MODEL="glm-5.3";
    static final String MINIMAX_MODEL="MiniMax-M4";
    static final String WORKBUDDY_MODEL="claude-opus-5.5";
    static final String GIFT_MODEL="glm-9-gift";

    static final String ANTHROPIC_REPLY="{\"id\":\"msg_fixture\",\"type\":\"message\",\"role\":\"assistant\","
            +"\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\","
            +"\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}";
    static final String ANTHROPIC_SSE="event: message_start\ndata: {\"type\":\"message_start\",\"message\":"
            +"{\"id\":\"msg_fixture\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],"
            +"\"usage\":{\"input_tokens\":1}}}\n\n"
            +"event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,"
            +"\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
            +"event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
            +"\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n"
            +"event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
            +"event: message_delta\ndata: {\"type\":\"message_delta\","
            +"\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n"
            +"event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";

    static JSONObject provider(String id,String protocol,String base,String model){
        return new JSONObject().put("id",id).put("protocol",protocol).put("baseUrl",base)
                .put("models",new JSONArray().put(model));
    }

    static JSONObject middlewareSet(int maxTokens){
        return new JSONObject().put("paramOverride",
                new JSONObject().put("set",new JSONObject().put("max_tokens",maxTokens)));
    }
    static JSONObject middlewareCap(int maxTokens){
        return new JSONObject().put("paramOverride",new JSONObject().put("maxTokensCap",maxTokens));
    }
    static JSONObject config(JSONObject provider,int guardCap){
        JSONObject cfg=new JSONObject().put("setup",new JSONObject().put("done",true))
                .put("server",new JSONObject().put("authKey","fixture-auth"))
                .put("privacy",new JSONObject().put("enabled",false))
                .put("providers",new JSONArray().put(provider))
                .put("routing",new JSONObject().put("groupsEnabled",true))
                .put("failover",new JSONObject().put("enabled",true).put("maxTargets",1).put("maxAttempts",1));
        cfg.put("guard",new JSONObject().put("enabled",true).put("maxOutputTokens",Math.max(0,guardCap)));
        return cfg;
    }
    static JSONObject chatBody(String route,Integer maxTokens){
        JSONObject body=new JSONObject().put("model",route).put("stream",false)
                .put("messages",new JSONArray().put(new JSONObject().put("role","user").put("content","hello")));
        if(maxTokens!=null)body.put("max_tokens",maxTokens.intValue());
        return body;
    }
    static JSONObject messagesBody(String route,Integer maxTokens){
        JSONObject body=new JSONObject().put("model",route).put("stream",false)
                .put("messages",new JSONArray().put(new JSONObject().put("role","user").put("content","hello")));
        if(maxTokens!=null)body.put("max_tokens",maxTokens.intValue());
        return body;
    }

    static final class Session implements AutoCloseable {
        final VendorPolicyGatewayHttpTest.Gateway gateway;
        final VendorPolicyGatewayHttpTest.Upstream upstream;
        private final Path journalDir;
        Session(JSONObject cfg,VendorPolicyGatewayHttpTest.Upstream upstream,
                boolean minimaxLease)throws Exception{
            this.upstream=upstream;
            this.gateway=new VendorPolicyGatewayHttpTest.Gateway(cfg,upstream,false);
            if(minimaxLease){
                journalDir=Files.createTempDirectory("quirks-output-minimax-");
                ResponsesGatewayOfflineTest.set(gateway.gateway,"miniMaxJournal",
                        MiniMaxTestJournal.fixture(journalDir.toFile()));
                gateway.gateway.setMiniMaxRefreshForTests(token->{
                    throw new AssertionError("a fresh fixture token must not refresh");
                });
            } else journalDir=null;
        }

        VendorPolicyGatewayHttpTest.Result post(String path,JSONObject body)throws Exception{
            return send(path,body,false);
        }

        VendorPolicyGatewayHttpTest.Result postAnthropic(String path,JSONObject body)throws Exception{
            return send(path,body,true);
        }
        private VendorPolicyGatewayHttpTest.Result send(String path,JSONObject body,boolean anthropicClient)
                throws Exception{
            HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+gateway.getListeningPort()+path)
                    .openConnection();
            c.setConnectTimeout(5000); c.setReadTimeout(20000);
            c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setRequestProperty("Content-Type","application/json");
            c.setRequestProperty("Authorization","Bearer fixture-auth");
            c.setRequestProperty("Accept-Encoding","identity");
            if(anthropicClient)c.setRequestProperty("anthropic-version","2023-06-01");
            try(OutputStream out=c.getOutputStream()){
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            VendorPolicyGatewayHttpTest.Result result=new VendorPolicyGatewayHttpTest.Result();
            result.status=c.getResponseCode();
            InputStream in=result.status>=400?c.getErrorStream():c.getInputStream();
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(in!=null)try(InputStream stream=in){
                byte[] buffer=new byte[4096]; int n;
                while((n=stream.read(buffer))!=-1)out.write(buffer,0,n);
            }
            result.body=out.toString("UTF-8");
            c.disconnect();
            return result;
        }
        public void close()throws Exception{
            gateway.close();
            if(journalDir!=null)try(java.util.stream.Stream<Path> files=Files.walk(journalDir)){
                files.sorted(java.util.Comparator.reverseOrder()).forEach(p->{
                    try{Files.deleteIfExists(p);}catch(java.io.IOException ignored){ }
                });
            }
        }
    }

    static VendorPolicyGatewayHttpTest.Upstream upstream(String contentType,String reply)throws Exception{
        return new VendorPolicyGatewayHttpTest.Upstream((request,count)->
                new VendorPolicyGatewayHttpTest.Reply(200,contentType,reply));
    }
    static JSONObject sentBody(VendorPolicyGatewayHttpTest.Upstream upstream){
        check(upstream.requests.size()==1,"exactly one physical upstream request, got "+upstream.requests.size()
                +(upstream.failure==null?"":" failure="+upstream.failure));
        return upstream.requests.get(0).body;
    }
    static int sentMaxTokens(VendorPolicyGatewayHttpTest.Upstream upstream){
        return sentBody(upstream).optInt("max_tokens",-1);
    }

    // ------------------------------------------------------------------ translated paths

    static void zcodeAnthropicFallbackReachesTheWire()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",chatBody("zcode/"+ZCODE_MODEL,null));
            check(r.status==200,"zcode Anthropic translation succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"the packaged default is the outbound max_tokens: "+sentBody(up));
        }
    }

    static void streamingClientGetsTheSameValue()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",ANTHROPIC_SSE);
            Session s=new Session(config(p,0),up,false)){
            JSONObject body=chatBody("zcode/"+ZCODE_MODEL,null).put("stream",true);
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",body);
            check(r.status==200,"streaming translation succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"a streaming request carries the same default: "+sentBody(up));
        }
    }

    static void clientValueWins()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("zcode/"+ZCODE_MODEL,Integer.valueOf(CLIENT)));
            check(r.status==200,"explicit client limit succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==CLIENT,"the client value is authoritative: "+sentBody(up));
        }
    }

    static void catalogValueWins()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"))
                .put("modelMeta",new JSONObject().put(ZCODE_MODEL,new JSONObject().put("maxOutput",CATALOG)));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",chatBody("zcode/"+ZCODE_MODEL,null));
            check(r.status==200,"catalog default succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==CATALOG,"the catalog value outranks the default: "+sentBody(up));
        }
    }

    static void builtInCapabilityWins()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_BUILTIN_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("zcode/"+ZCODE_BUILTIN_MODEL,null));
            check(r.status==200,"built-in capability succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==128000,"the built-in model limit outranks the default: "+sentBody(up));
        }
    }

    static void guardCapsFallback()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,GUARD),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",chatBody("zcode/"+ZCODE_MODEL,null));
            check(r.status==200,"guard-capped fallback succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==GUARD,"Guard still caps the value: "+sentBody(up));
        }
    }

    static void minimaxCodeFallbackReachesTheWire()throws Exception{
        // protocol "minimax" is what carries the account lease; the destination is still Messages.
        JSONObject p=provider("minimax-code","minimax","https://api.minimax.example/anthropic",MINIMAX_MODEL)
                .put("accounts",new JSONArray().put(new JSONObject().put("id","fixture-account")
                        .put("access","fixture-token").put("token","fixture-token")
                        .put("refresh","fixture-refresh")
                        .put("expires",System.currentTimeMillis()+3600000)));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,true)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("minimax-code/"+MINIMAX_MODEL,null));
            check(r.status==200,"MiniMax Code translation succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"the default reaches the MiniMax Code body: "+sentBody(up));
        }
    }

    static void zcodeGiftFallbackReachesTheWire()throws Exception{
        JSONObject p=provider("zcode","openai","https://zapi.example/v1",GIFT_MODEL)
                .put("accounts",new JSONArray().put(new JSONObject().put("id","gift-account")
                        .put("jwt","fixture-jwt").put("device","fixture-device")));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            FakeGift gift=new FakeGift();
            s.gateway.gateway.setGiftTransportForTest(gift);
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",chatBody("zcode/"+GIFT_MODEL,null));
            check(gift.bodies.size()==1,"the gift channel opened exactly one stream, got "+gift.bodies.size()
                    +" status="+r.status+" body="+r.body);
            check(gift.bodies.get(0).optInt("max_tokens",-1)==FALLBACK,
                    "the gift body carries the packaged default: "+gift.bodies.get(0));
            check(up.requests.isEmpty(),"the paid key route was not used");
        }
    }

    static final class FakeGift implements GatewayServer.GiftTransport {
        final List<JSONObject> bodies=Collections.synchronizedList(new ArrayList<JSONObject>());
        public JSONObject summary(String jwt,String device){
            return new JSONObject().put("ok",true).put("buckets",new JSONArray().put(new JSONObject()
                    .put("remaining",1)
                    .put("capabilities",new JSONArray().put("model:"+GIFT_MODEL))));
        }
        public ZCodeGift.Stream open(String jwt,String device,String site,String model,JSONObject body,boolean dressed){
            bodies.add(new JSONObject(body.toString()));
            ZCodeGift.Stream stream=new ZCodeGift.Stream();
            stream.status=200; stream.sent=true;
            stream.is=new ByteArrayInputStream(ANTHROPIC_SSE.getBytes(StandardCharsets.UTF_8));
            return stream;
        }
    }

    // ------------------------------------------------------------------ WorkBuddy native relay

    static JSONObject workbuddyProvider(String model){
        return new JSONObject().put("id","workbuddy").put("protocol","openai")
                .put("baseUrl","https://copilot.tencent.com/v2")
                .put("keys",new JSONArray().put("ck_fixture_workbuddy_token"))
                .put("models",new JSONArray().put(model));
    }

    static void workBuddyNativeFallbackReachesTheWire()throws Exception{
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                    WorkBuddyNativeGatewayHttpTest.BASE);
            Session s=new Session(config(workbuddyProvider(WORKBUDDY_MODEL),0),up,
                    false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("workbuddy/"+WORKBUDDY_MODEL,null));
            check(r.status==200,"WorkBuddy native relay succeeds: "+r.status+" "+r.body);
            JSONObject sent=sentBody(up);
            check(sent.optInt("max_tokens",-1)==FALLBACK,"the 16384 translation fallback survives: "+sent);
            check("claude-opus-5.5".equals(sent.optString("model")),"the resolved model is unchanged");
            check(sent.optBoolean("stream"),"the relay still forces upstream SSE");
        }
    }

    static void workBuddyNativeGuardCaps()throws Exception{
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                    WorkBuddyNativeGatewayHttpTest.BASE);
            Session s=new Session(config(workbuddyProvider(WORKBUDDY_MODEL),GUARD),up,
                    false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("workbuddy/"+WORKBUDDY_MODEL,null));
            check(r.status==200,"WorkBuddy native guard succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==GUARD,"Guard still caps the relay body: "+sentBody(up));
        }
    }

    static void workBuddyNativeCatalogWins()throws Exception{
        JSONObject p=workbuddyProvider(WORKBUDDY_MODEL).put("modelMeta",new JSONObject()
                .put(WORKBUDDY_MODEL,new JSONObject().put("maxOutput",CATALOG)));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                    WorkBuddyNativeGatewayHttpTest.BASE);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("workbuddy/"+WORKBUDDY_MODEL,null));
            check(r.status==200,"WorkBuddy native catalog succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==CATALOG,"the catalog outranks the default on the relay too: "+sentBody(up));
        }
    }

    static void workBuddyNativeClientValueWins()throws Exception{
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                    WorkBuddyNativeGatewayHttpTest.BASE);
            Session s=new Session(config(workbuddyProvider(WORKBUDDY_MODEL),0),up,
                    false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("workbuddy/"+WORKBUDDY_MODEL,Integer.valueOf(CLIENT)));
            check(r.status==200,"WorkBuddy native explicit limit succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==CLIENT,"the client value outranks the default on the relay: "+sentBody(up));
        }
    }

    static void workBuddyNativeDirectKeepsItsFallback()throws Exception{
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                    WorkBuddyNativeGatewayHttpTest.BASE);
            Session s=new Session(config(workbuddyProvider(WORKBUDDY_MODEL),0),up,
                    false)){
            VendorPolicyGatewayHttpTest.Result r=s.postAnthropic("/v1/messages",
                    messagesBody("workbuddy/"+WORKBUDDY_MODEL,null));
            check(r.status==200,"native direct relay succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"a native direct request keeps the generic fallback: "+sentBody(up));
        }
    }

    // ------------------------------------------------------------------ middleware precedence

    static void middlewareSetValueIsNeverReplaced()throws Exception{
        for(Integer middleware:new Integer[]{Integer.valueOf(FALLBACK),Integer.valueOf(50000)}){
            JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                    .put("keys",new JSONArray().put("fixture-key"));
            JSONObject cfg=config(p,0).put("middleware",middlewareSet(middleware.intValue()));
            try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
                Session s=new Session(cfg,up,false)){
                VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                        chatBody("zcode/"+ZCODE_MODEL,null));
                check(r.status==200,"zcode middleware "+middleware+" succeeds: "+r.status+" "+r.body);
                check(sentMaxTokens(up)==middleware.intValue(),
                        "the middleware value "+middleware+" outranks the default: "+sentBody(up));
            }
            try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                        WorkBuddyNativeGatewayHttpTest.BASE);
                Session s=new Session(config(workbuddyProvider(WORKBUDDY_MODEL),0)
                        .put("middleware",middlewareSet(middleware.intValue())),up,
                        false)){
                VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                        chatBody("workbuddy/"+WORKBUDDY_MODEL,null));
                check(r.status==200,"relay middleware "+middleware+" succeeds: "+r.status+" "+r.body);
                check(sentMaxTokens(up)==middleware.intValue(),
                        "a relay middleware value "+middleware+" is not mistaken for the fallback: "+sentBody(up));
            }
        }
    }

    static void middlewareSetValueReachesTheGiftBody()throws Exception{
        JSONObject p=provider("zcode","openai","https://zapi.example/v1",GIFT_MODEL)
                .put("accounts",new JSONArray().put(new JSONObject().put("id","gift-account")
                        .put("jwt","fixture-jwt").put("device","fixture-device")));
        JSONObject cfg=config(p,0).put("middleware",middlewareSet(50000));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(cfg,up,false)){
            FakeGift gift=new FakeGift();
            s.gateway.gateway.setGiftTransportForTest(gift);
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",chatBody("zcode/"+GIFT_MODEL,null));
            check(gift.bodies.size()==1,"one gift stream, got "+gift.bodies.size()+" status="+r.status);
            check(gift.bodies.get(0).optInt("max_tokens",-1)==50000,
                    "the middleware value reaches the gift body: "+gift.bodies.get(0));
        }
    }

    static void middlewareCapOnTheConstantIsNotTheFallback()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        JSONObject cfg=config(p,0).put("middleware",middlewareCap(FALLBACK));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(cfg,up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("zcode/"+ZCODE_MODEL,Integer.valueOf(50000)));
            check(r.status==200,"capped request succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"the middleware cap is not the fallback: "+sentBody(up));
        }
    }

    static void clientValueOnTheConstantIsNotTheFallback()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("zcode/"+ZCODE_MODEL,Integer.valueOf(FALLBACK)));
            check(r.status==200,"explicit 16384 succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"a client 16384 is not replaced by the default: "+sentBody(up));
        }
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                    WorkBuddyNativeGatewayHttpTest.BASE);
            Session s=new Session(config(workbuddyProvider(WORKBUDDY_MODEL),0),up,
                    false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("workbuddy/"+WORKBUDDY_MODEL,Integer.valueOf(FALLBACK)));
            check(r.status==200,"relay explicit 16384 succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"a relay client 16384 stays the client's: "+sentBody(up));
        }
    }

    static void catalogValueOnTheConstantIsNotTheFallback()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"))
                .put("modelMeta",new JSONObject().put(ZCODE_MODEL,
                        new JSONObject().put("maxOutput",FALLBACK)));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",chatBody("zcode/"+ZCODE_MODEL,null));
            check(r.status==200,"catalog 16384 succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"a catalog 16384 is not replaced by the default: "+sentBody(up));
        }
        JSONObject relay=workbuddyProvider(WORKBUDDY_MODEL).put("modelMeta",new JSONObject()
                .put(WORKBUDDY_MODEL,new JSONObject().put("maxOutput",FALLBACK)));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("text/event-stream",
                    WorkBuddyNativeGatewayHttpTest.BASE);
            Session s=new Session(config(relay,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("workbuddy/"+WORKBUDDY_MODEL,null));
            check(r.status==200,"relay catalog 16384 succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==FALLBACK,"a relay catalog 16384 stays the model's: "+sentBody(up));
        }
    }

    static void guardCapsANamedValue()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,GUARD),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",
                    chatBody("zcode/"+ZCODE_MODEL,Integer.valueOf(50000)));
            check(r.status==200,"guarded explicit value succeeds: "+r.status+" "+r.body);
            check(sentMaxTokens(up)==GUARD,"Guard lowers the client value, not to the default: "+sentBody(up));
        }
    }

    static void theDeclarationOutranksTheDefault()throws Exception{
        GatewayServer server=ResponsesGatewayOfflineTest.gateway(1);
        try{
            Class<?> targetClass=Class.forName("com.gaeul.allin.GatewayServer$RouteTarget");
            java.lang.reflect.Constructor<?> ctor=targetClass.getDeclaredConstructor();ctor.setAccessible(true);
            Object target=ctor.newInstance();
            for(String[] pair:new String[][]{{"providerId","zcode"},{"protocol","anthropic"},
                    {"upstreamModel",ZCODE_MODEL},{"isAnthropic","true"}}){
                java.lang.reflect.Field f=targetClass.getDeclaredField(pair[0]);f.setAccessible(true);
                // RouteTarget.isAnthropic is a boolean; the string rows are set by assignment.
                f.set(target,"isAnthropic".equals(pair[0])?Boolean.TRUE:(Object)pair[1]);
            }
            java.lang.reflect.Method effective=GatewayServer.class.getDeclaredMethod("effectiveOutputLimit",
                    targetClass,JSONObject.class,ContextGuard.Config.class);
            effective.setAccessible(true);
            java.lang.reflect.Field contextField=GatewayServer.class.getDeclaredField("REQUEST_CONTEXT");
            contextField.setAccessible(true);
            @SuppressWarnings("unchecked")
            ThreadLocal<RequestContext> contextSlot=(ThreadLocal<RequestContext>)contextField.get(null);
            java.lang.reflect.Field namedField=GatewayServer.class.getDeclaredField("CLIENT_OUTPUT_LIMIT");
            namedField.setAccessible(true);
            @SuppressWarnings("unchecked")
            ThreadLocal<Integer> named=(ThreadLocal<Integer>)namedField.get(null);
            RequestContext context=new RequestContext("chat",NetworkPolicy.capture(),60000,"","",0);
            ContextGuard.Config guard=new ContextGuard.Config();
            JSONObject noLimit=new JSONObject().put("model",ZCODE_MODEL);
            try{
                contextSlot.set(context);
                named.remove();
                Object filled=effective.invoke(server,target,noLimit,guard);
                check(((Integer)filled).intValue()==FALLBACK,"with nothing declared the default fills the constant: "+filled);
                // The recorded declaration survives a payload copy that no longer carries the field.
                named.set(Integer.valueOf(50000));
                Object kept=effective.invoke(server,target,noLimit,guard);
                check(((Integer)kept).intValue()==50000,
                        "a declared value is not replaced even when the payload copy lost it: "+kept);
                named.set(Integer.valueOf(FALLBACK));
                Object asNamed=effective.invoke(server,target,noLimit,guard);
                check(((Integer)asNamed).intValue()==FALLBACK,
                        "a declared 16384 is a declaration, not the fallback: "+asNamed);
            } finally {
                named.remove();
                contextSlot.remove();
            }
        } finally { server.stop(); }
    }

    // ------------------------------------------------------------------ excluded paths

    static void nativeDirectOnAnthropicKeepsItsOmission()throws Exception{
        JSONObject p=provider("zcode","anthropic","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",ANTHROPIC_REPLY);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.postAnthropic("/v1/messages",messagesBody("zcode/"+ZCODE_MODEL,null));
            check(r.status==200,"native direct Anthropic succeeds: "+r.status+" "+r.body);
            check(!sentBody(up).has("max_tokens"),
                    "the client's omission is preserved, no fallback: "+sentBody(up));
        }
    }

    static void plainZCodeChatIsUntouched()throws Exception{
        JSONObject p=provider("zcode","openai","https://zapi.example/v1",ZCODE_MODEL)
                .put("keys",new JSONArray().put("fixture-key"));
        // A non-streaming chat client, so the reply is one JSON chat.completion.
        try(VendorPolicyGatewayHttpTest.Upstream up=upstream("application/json",
                    VendorPolicyGatewayHttpTest.CHAT);
            Session s=new Session(config(p,0),up,false)){
            VendorPolicyGatewayHttpTest.Result r=s.post("/v1/chat/completions",chatBody("zcode/"+ZCODE_MODEL,null));
            check(r.status==200,"plain ZCode chat succeeds: "+r.status+" "+r.body);
            check(!sentBody(up).has("max_tokens"),
                    "plain chat gets no default at all: "+sentBody(up));
        }
    }

    public static void main(String[] args)throws Exception{
        zcodeAnthropicFallbackReachesTheWire();
        streamingClientGetsTheSameValue();
        clientValueWins();
        catalogValueWins();
        builtInCapabilityWins();
        guardCapsFallback();
        minimaxCodeFallbackReachesTheWire();
        zcodeGiftFallbackReachesTheWire();
        workBuddyNativeFallbackReachesTheWire();
        workBuddyNativeGuardCaps();
        workBuddyNativeCatalogWins();
        workBuddyNativeClientValueWins();
        workBuddyNativeDirectKeepsItsFallback();
        middlewareSetValueIsNeverReplaced();
        middlewareSetValueReachesTheGiftBody();
        middlewareCapOnTheConstantIsNotTheFallback();
        clientValueOnTheConstantIsNotTheFallback();
        catalogValueOnTheConstantIsNotTheFallback();
        guardCapsANamedValue();
        theDeclarationOutranksTheDefault();
        nativeDirectOnAnthropicKeepsItsOmission();
        plainZCodeChatIsUntouched();
        System.out.println("AnthropicPackageDefaultsHttpTest PASS");
    }
}
