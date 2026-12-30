package com.gaeul.allin;

import fi.iki.elonen.NanoHTTPD;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Real gateway HTTP for Trae Max and account credits; only the Trae upstream is loopback. */
public final class TraeMaxUsageGatewayHttpTest {
    private static final String AUTH="fixture-gateway-key";
    private static final String TOKEN="synthetic-trae-account-token";
    private static final String CHAT_PATH="/api/agent/v5/generate";
    private static final String USAGE_PATH="/trae/api/v2/pay/ide_user_ent_usage";
    private static final String CHAT_SSE="event: output_text_delta\ndata: {\"delta\":\"fixture answer\"}\n\n"
            +"event: token_usage\ndata: {\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}\n\n"
            +"event: request_completion\ndata: {\"status\":\"completed\"}\n\n";

    private static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    /** A local-only synthetic Trae server. It never forwards a request elsewhere. */
    private static final class TraeFixture extends NanoHTTPD implements AutoCloseable {
        final AtomicInteger calls=new AtomicInteger();
        volatile String path="", requestBody="", authorization="", uid="";
        volatile Throwable failure;
        volatile String usageOverride;
        volatile long lastFutureSec;
        final boolean usage;
        volatile int rejectStatus;

        TraeFixture(boolean usage) throws Exception {
            super("127.0.0.1",0); this.usage=usage;
            start(NanoHTTPD.SOCKET_READ_TIMEOUT,false);
        }
        @Override public Response serve(IHTTPSession session) {
            try {
                path=session.getUri();
                Map<String,String> headers=session.getHeaders();
                authorization=headers.get("authorization"); uid=headers.get("x-uid");
                Map<String,String> files=new HashMap<>();
                if(session.getMethod()==Method.POST) session.parseBody(files);
                requestBody=files.getOrDefault("postData",""); calls.incrementAndGet();
                if(rejectStatus>0 && CHAT_PATH.equals(path)) {
                    String err="{\"code\":4011,\"message\":\"access_rejected [U002]\",\"detail\":\"private-fixture-text\"}";
                    if(rejectStatus==200)return newFixedLengthResponse(Response.Status.OK,"text/event-stream","event: error\ndata: "+err+"\n\n");
                    if(rejectStatus==429)err="{\"error\":{\"code\":4011,\"message\":\"private-fixture-text\"}}";
                    return newFixedLengthResponse(Response.Status.lookup(rejectStatus),"application/json",err);
                }
                if(usage && USAGE_PATH.equals(path)) {
                    if(usageOverride!=null)return newFixedLengthResponse(Response.Status.OK,"application/json; charset=UTF-8",usageOverride);
                    long futureSec=(System.currentTimeMillis()/1000L)+86400L*30L;
                    lastFutureSec=futureSec;
                    long pastSec=(System.currentTimeMillis()/1000L)-86400L;
                    long spentSoonSec=(System.currentTimeMillis()/1000L)+86400L*5L;
                    String json="{\"is_credits_billing\":false,\"user_entitlement_pack_list\":["
                            +"{\"entitlement_base_info\":{\"quota\":{\"credits_limit\":500},\"end_time\":"+pastSec+"},\"usage\":{\"credits_amount\":100}},"
                            +"{\"entitlement_base_info\":{\"quota\":{\"credits_limit\":400},\"end_time\":null,\"expire_time\":"+pastSec+"},\"usage\":{\"credits_amount\":50}},"
                            +"{\"entitlement_base_info\":{\"quota\":{\"credits_limit\":25},\"end_time\":"+spentSoonSec+"},\"usage\":{\"credits_amount\":25}},"
                            +"{\"entitlement_base_info\":{\"quota\":{\"credits_limit\":300},\"end_time\":"+futureSec+"},\"usage\":{\"credits_amount\":75}},"
                            +"{\"entitlement_base_info\":{\"quota\":{}},\"usage\":{}},"
                            +"{\"entitlement_base_info\":{\"quota\":{\"credits_limit\":75}},\"usage\":{\"credits_amount\":0}}]}";
                    return newFixedLengthResponse(Response.Status.OK,"application/json; charset=UTF-8",json);
                }
                if(!usage && CHAT_PATH.equals(path))
                    return newFixedLengthResponse(Response.Status.OK,"text/event-stream; charset=UTF-8",CHAT_SSE);
                return newFixedLengthResponse(Response.Status.NOT_FOUND,"application/json; charset=UTF-8","{}");
            } catch(Throwable e) {
                failure=e;
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,"application/json; charset=UTF-8","{}");
            }
        }
        @Override public void close() { stop(); }
    }

    private static final class Gateway extends NanoHTTPD implements AutoCloseable {
        final GatewayServer inner;
        Gateway(JSONObject config,Path dir,TraeFixture upstream) throws Exception {
            super("127.0.0.1",0);
            inner=RoutingSetupOfflineTest.server(config);
            ResponsesGatewayOfflineTest.set(inner,"configFile",dir.resolve("config.json").toFile());
            ResponsesGatewayOfflineTest.set(inner,"groupTurns",new java.util.concurrent.ConcurrentHashMap<String,Integer>());
            Files.write(dir.resolve("config.json"),bytes(config.toString()));
            GatewayManagementCredential.init(dir.toFile());
            inner.setTraeOriginForTests("http://127.0.0.1:"+upstream.getListeningPort());
            start(NanoHTTPD.SOCKET_READ_TIMEOUT,true);
        }
        @Override public Response serve(IHTTPSession session) { return inner.serve(session); }
        @Override protected boolean useGzipWhenAccepted(Response response) { return inner.useGzipWhenAccepted(response); }
        @Override public void close() { stop(); inner.retireForRestore(); }
    }

    private static JSONObject config(TraeFixture upstream) throws Exception {
        JSONObject maxMeta=new JSONObject().put("function","solo_agent").put("modelName","fixture__max")
                .put("maxOutput",128).put("multimodal",false).put("base","fixture")
                .put("contextWindow",1000000).put("maxMode",true);
        JSONObject account=TraeDevice.create().put("id","trae-account-fixture").put("generation","generation-fixture")
                .put("token",TOKEN).put("refresh","synthetic-refresh").put("expires",System.currentTimeMillis()+86400000L)
                .put("uid","synthetic-uid").put("name","Fixture account").put("enabled",true)
                .put("models",new JSONArray().put("fixture-max"))
                .put("modelMeta",new JSONObject().put("fixture-max",maxMeta));
        JSONObject provider=new JSONObject().put("id","trae-cn").put("status","ported").put("protocol","trae")
                .put("enabled",true).put("baseUrl","https://unused.invalid").put("keys",new JSONArray().put(TOKEN))
                .put("models",new JSONArray().put("fixture-max"))
                .put("modelMeta",new JSONObject().put("fixture-max",maxMeta))
                .put("accounts",new JSONArray().put(account));
        String origin="http://127.0.0.1:"+upstream.getListeningPort();
        return new JSONObject().put("setup",new JSONObject().put("done",true))
                .put("server",new JSONObject().put("authKey",AUTH))
                .put("privacy",new JSONObject().put("enabled",false))
                .put("providers",new JSONArray().put(provider))
                .put("groups",new JSONArray().put(new JSONObject().put("id","trae-max-fixture").put("strategy","order")
                        .put("targets",new JSONArray().put("trae-cn/fixture-max"))))
                .put("routing",new JSONObject().put("groupsEnabled",true))
                .put("failover",new JSONObject().put("enabled",false));
    }

    private static final class Result { int status; String body; }
    private static Result http(Gateway gateway,String path,String method,JSONObject payload) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+gateway.getListeningPort()+path).openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(10000); c.setRequestMethod(method);
        c.setRequestProperty("Accept-Encoding","identity");
        c.setRequestProperty("Authorization","Bearer "+(path.startsWith("/api/")?GatewayManagementCredential.get():AUTH));
        if(payload!=null) {
            c.setDoOutput(true); c.setRequestProperty("Content-Type","application/json");
            try(java.io.OutputStream out=c.getOutputStream()) { out.write(bytes(payload.toString())); }
        }
        Result result=new Result(); result.status=c.getResponseCode();
        InputStream in=result.status>=400?c.getErrorStream():c.getInputStream();
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        if(in!=null) try(InputStream input=in) { byte[] buffer=new byte[2048]; int n; while((n=input.read(buffer))!=-1)out.write(buffer,0,n); }
        result.body=out.toString("UTF-8"); c.disconnect(); return result;
    }

    private static void maxThroughGateway(Path root) throws Exception {
        try(TraeFixture upstream=new TraeFixture(false)) {
            JSONObject config=config(upstream);
            try(Gateway gateway=new Gateway(config,Files.createDirectory(root.resolve("max")),upstream)) {
                JSONObject request=new JSONObject().put("model","trae-cn/fixture-max").put("stream",false).put("max_tokens",64)
                        .put("messages",new JSONArray().put(new JSONObject().put("role","user").put("content","hello")));
                Result result=http(gateway,"/v1/chat/completions","POST",request);
                check(result.status==200&&result.body.contains("fixture answer"),
                        "Max must complete via v5; got HTTP "+result.status+" "+result.body);
                check(upstream.calls.get()==1&&CHAT_PATH.equals(upstream.path),"Trae Max must reach only the mocked chat endpoint");
                check(("Cloud-IDE-JWT "+TOKEN).equals(upstream.authorization),"Trae account authorization header");
                JSONObject wire=new JSONObject(upstream.requestBody);
                JSONObject agent=wire.getJSONObject("run_context").getJSONObject("agent");
                check("solo_agent_remote".equals(agent.getString("agent_type")),"Max agent for fixture");
                check("fixture".equals(agent.getString("config_name")),"Max uses its base config name");
                check("fixture__max".equals(agent.getString("model_name")),"Max keeps the upstream variant name");
                check(agent.getInt("mode_type")==2,"Max mode enabled");
                JSONObject usage=new JSONObject(result.body).getJSONObject("usage");
                check(usage.getInt("prompt_tokens")==5 && usage.getInt("completion_tokens")==2 && usage.getInt("total_tokens")==7,"Max token accounting");
                check(upstream.failure==null,"mock chat fixture");
            }
        }
    }

    private static void usageThroughGateway(Path root) throws Exception {
        try(TraeFixture upstream=new TraeFixture(true)) {
            TraeAuth.setFixtureBase("http://127.0.0.1:"+upstream.getListeningPort());
            try {
                JSONObject config=config(upstream);
                try(Gateway gateway=new Gateway(config,Files.createDirectory(root.resolve("usage")),upstream)) {
                    Result result=http(gateway,"/api/providers/billing?provider=trae-cn","GET",null);
                    check(result.status==200,"Trae billing route should respond; got HTTP "+result.status+" "+result.body);
                    check(upstream.calls.get()==1&&USAGE_PATH.equals(upstream.path),
                            "Trae billing must call the mocked ide_user_ent_usage endpoint (not report not_provided); gateway returned "+result.body);
                    check(("Cloud-IDE-JWT "+TOKEN).equals(upstream.authorization),"usage request uses account Cloud-IDE-JWT");
                    check("synthetic-uid".equals(upstream.uid),"usage request preserves Trae account identity headers");
                    check(new JSONObject(upstream.requestBody).toString().equals(new JSONObject().put("require_usage",true).put("req_source",0).toString()),
                            "usage request body follows Trae CN contract");
                    JSONObject response=new JSONObject(result.body);
                    JSONArray accounts=response.optJSONArray("accounts");
                    check(accounts!=null&&accounts.length()==1,"one fixture account in billing response");
                    JSONObject allowance=accounts.getJSONObject(0).optJSONObject("allowance");
                    check(allowance!=null&&"allowance".equals(allowance.optString("kind"))
                                    &&"account".equals(allowance.optString("scope"))&&"credits".equals(allowance.optString("unit")),
                            "Trae credits are returned as an account allowance");
                    check(!allowance.has("remaining"),"Trae CN usage is reported as a credits window, not a balance");
                    JSONArray windows=allowance.optJSONArray("windows");
                    check(windows!=null&&windows.length()==1,"feature-only entitlement packs do not create a credits window");
                    JSONObject credits=windows.getJSONObject(0);
                    check("Credits".equals(credits.optString("name"))&&credits.optDouble("used",-1)==25
                                    &&credits.optDouble("amount",-1)==100&&credits.optDouble("limit",-1)==400
                                    &&"credits".equals(credits.optString("unit")),
                            "credits window aggregates pack usage and limits like the community reference");
                    check(credits.optString("resetsAt").endsWith("Z") && !credits.optString("resetsAt").isEmpty(),"earliest active pack expiry is retained (ignoring past/spent packs)");
                    check(credits.optLong("runsOutAt",0) == upstream.lastFutureSec * 1000L && Math.abs(credits.optDouble("runsOut",-1)-225.0)<0.001,"active expiring pack credits are exposed via exact runsOutAt/runsOut");
                    check(credits.optDouble("remaining",-1)==300 && credits.optDouble("total",-1)==400 && credits.optDouble("remainingPercent",-1)==75,"Trae allowance normalizes actual remaining credits for the dashboard");
                    check(credits.optString("resetAt").equals(credits.optString("resetsAt")),"reset time reaches the shared dashboard schema");
                    check(allowance.optLong("observedAt",0)>0,"usage snapshot records observation time");
                    double[][] cases={{1.0051,0.0049,1.0},{100,150,0},{0,0,0}};
                    for(double[] sample:cases) {
                        upstream.usageOverride=new JSONObject().put("user_entitlement_pack_list",new JSONArray().put(new JSONObject().put("entitlement_base_info",new JSONObject().put("quota",new JSONObject().put("credits_limit",sample[0]))).put("usage",new JSONObject().put("credits_amount",sample[1])))).toString();
                        JSONObject next=new JSONObject(http(gateway,"/api/providers/billing?provider=trae-cn","GET",null).body).getJSONArray("accounts").getJSONObject(0).getJSONObject("allowance");
                        double remaining=next.has("remaining")?next.getDouble("remaining"):next.getJSONArray("windows").getJSONObject(0).optDouble("remaining",-1);
                        check(Math.abs(remaining-sample[2])<0.0000001,"remaining is clamped and rounded after subtraction, including a known zero allowance");
                    }
                    long expiredSec=(System.currentTimeMillis()/1000L)-3600L;
                    upstream.usageOverride=new JSONObject().put("user_entitlement_pack_list",new JSONArray()
                            .put(new JSONObject().put("entitlement_base_info",new JSONObject().put("end_time",JSONObject.NULL).put("expire_time",expiredSec).put("quota",new JSONObject().put("credits_limit",200))).put("usage",new JSONObject().put("credits_amount",10)))
                            .put(new JSONObject().put("entitlement_base_info",new JSONObject().put("end_time",expiredSec).put("quota",new JSONObject().put("credits_limit",-1))))).toString();
                    JSONObject allExpired=new JSONObject(http(gateway,"/api/providers/billing?provider=trae-cn","GET",null).body).getJSONArray("accounts").getJSONObject(0).getJSONObject("allowance");
                    check(allExpired.optDouble("remaining",-1)==0 && allExpired.optJSONArray("windows").length()==0 && !allExpired.optBoolean("unlimited",false),"all expired packs return known remaining=0 and never claim unlimited");
                    upstream.usageOverride=new JSONObject().put("user_entitlement_pack_list",new JSONArray()).toString();
                    JSONObject unknown=new JSONObject(http(gateway,"/api/providers/billing?provider=trae-cn","GET",null).body).getJSONArray("accounts").getJSONObject(0);
                    check(!unknown.has("allowance") && "unknown".equals(unknown.optString("errorKind")),"missing credit packs are unknown, never invented zero");
                    upstream.usageOverride=new JSONObject().put("user_entitlement_pack_list",new JSONArray().put(new JSONObject().put("entitlement_base_info",new JSONObject().put("quota",new JSONObject().put("credits_limit",-1))))).toString();
                    JSONObject unlimited=new JSONObject(http(gateway,"/api/providers/billing?provider=trae-cn","GET",null).body).getJSONArray("accounts").getJSONObject(0).getJSONObject("allowance");
                    check(unlimited.optBoolean("unlimited") && !unlimited.has("remaining"),"unlimited has no invented numeric balance");
                    check(upstream.failure==null,"mock billing fixture");
                }
            } finally { TraeAuth.setFixtureBase(null); }
        }
    }

    public static final class V5Evidence {
        public static void main(String[] args) throws Exception {
            Path root=Files.createTempDirectory("trae-evidence");
            UsageLedger.init(root.toFile());
            try(TraeFixture upstream=new TraeFixture(false); Gateway gateway=new Gateway(config(upstream),root,upstream)) {
                upstream.rejectStatus=Integer.parseInt(args[0]);
                JSONObject request=new JSONObject().put("model","trae-cn/fixture-max").put("stream",false)
                        .put("messages",new JSONArray().put(new JSONObject().put("role","user").put("content","hello")));
                Result result=http(gateway,"/v1/chat/completions","POST",request);
                String recent=UsageLedger.recentRequests(3).toString();
                int expectedCalls=upstream.rejectStatus==429?1:3;
                check(result.status==429 && upstream.calls.get()==expectedCalls && recent.contains("\"upstreamStatus\":"+upstream.rejectStatus)
                    && recent.contains("\"upstreamErrorCode\":\"4011\"") && recent.contains("\"physicalSends\":"+expectedCalls)
                    && recent.contains("access_rejected_u002")== (upstream.rejectStatus!=429)
                    && !recent.contains("private-fixture-text") && !result.body.contains("private-fixture-text"),result.status+" "+recent);
                Result blocked=http(gateway,"/v1/chat/completions","POST",request);
                check(blocked.status==429 && upstream.calls.get()==expectedCalls,"4011 cooldown blocks repeat without network: "+blocked.status);
                System.out.println("v5 evidence OK "+args[0]);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("trae-max-usage-gateway-http");
        maxThroughGateway(root);
        usageThroughGateway(root);
        System.out.println("TraeMaxUsageGatewayHttpTest OK");
    }
}
