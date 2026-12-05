package com.gaeul.allin;

import fi.iki.elonen.NanoHTTPD;
import com.gaeul.allin.json.*;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

public final class ProviderBillingGatewayHttpTest {
    static void check(boolean condition,String message) { if(!condition) throw new AssertionError(message); }
    static NanoHTTPD.IHTTPSession request(String ip,String method,String key,String id,String... accountIds) {
        // Management endpoints use the private management credential, not the inference key.
        String credential = "fixture-auth".equals(key) ? GatewayManagementCredential.get() : key;
        NanoHTTPD.IHTTPSession base=RoutingSetupOfflineTest.request(ip,"/api/providers/billing",method,"",credential);
        return (NanoHTTPD.IHTTPSession)Proxy.newProxyInstance(ProviderBillingGatewayHttpTest.class.getClassLoader(),new Class[]{NanoHTTPD.IHTTPSession.class},(p,m,a)-> {
            if(m.getName().equals("getParameters")) {
                Map<String, List<String>> parameters = new HashMap<>();
                parameters.put("provider", Collections.singletonList(id));
                if (accountIds.length > 0) parameters.put("accountId", Arrays.asList(accountIds));
                return parameters;
            }
            return m.invoke(base,a);
        });
    }
    static final class MiniConnection extends HttpURLConnection {
        final int status; final byte[] data; boolean disconnected;
        MiniConnection(String url,int status,String body) throws Exception { super(new URL(url)); this.status=status; data=body.getBytes(StandardCharsets.UTF_8); }
        public void disconnect() { disconnected=true; } public boolean usingProxy() { return false; } public void connect() { }
        public int getResponseCode() { return status; } public InputStream getInputStream() { return new ByteArrayInputStream(data); }
    }
    static void miniProtocol() throws Exception {
        String body="{\"base_resp\":{\"status_code\":0},\"model_remains\":[{\"model_name\":\"general\",\"current_interval_remaining_percent\":72,\"current_interval_status\":1,\"end_time\":1790818000000,\"current_weekly_remaining_percent\":0,\"current_weekly_status\":1}]}";
        java.util.List<MiniConnection> calls=new ArrayList<>();
        JSONObject raw=MiniMaxAuth.fetchAllowance("mini-secret","",url->{ MiniConnection c=new MiniConnection(url,calls.isEmpty()?500:200,body); calls.add(c); return c; });
        check(calls.size()==2 && calls.get(0).getURL().toString().equals("https://www.minimaxi.com/backend/account/token_plan/remains_percent") && calls.get(1).getURL().getPath().equals("/v1/api/openplatform/coding_plan/remains"),"minimax endpoints fallback");
        for(MiniConnection c:calls) { check(c.disconnected && c.getRequestMethod().equals("GET") && c.getRequestProperty("Authorization").equals("Bearer mini-secret") && c.getRequestProperty("X-Group-Id")==null,"minimax headers no group"); }
        JSONObject allowance=ProviderAllowance.fromMiniMax(raw); check(allowance.getJSONArray("windows").length()==2 && allowance.getJSONArray("windows").getJSONObject(1).getDouble("remainingPercent")==0,"minimax windows including zero");
        final MiniConnection[] group={null}; MiniMaxAuth.fetchAllowance("mini-secret","group-id",url->group[0]=new MiniConnection(url,200,body));
        check("group-id".equals(group[0].getRequestProperty("X-Group-Id")),"group header");
        boolean failed=false; try { MiniMaxAuth.fetchAllowance("x","",url->new MiniConnection(url,200,"{\"base_resp\":{\"status_code\":1004}}")); } catch(IOException expected) { failed=true; }
        check(failed,"invalid schema not zero");
    }
    static void boundedBillingStop() throws Exception {
        GatewayServer gateway = RoutingSetupOfflineTest.server(new JSONObject().put("providers", new JSONArray()));
        java.lang.reflect.Method dispatch = GatewayServer.class.getDeclaredMethod("dispatchBilling", String.class, Object.class, FutureTask.class);
        dispatch.setAccessible(true);
        CountDownLatch entered = new CountDownLatch(4), interrupted = new CountDownLatch(4);
        List<FutureTask<JSONObject>> tasks = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                FutureTask<JSONObject> task = new FutureTask<>(() -> {
                    entered.countDown();
                    try { Thread.sleep(30_000); }
                    catch (InterruptedException expected) { interrupted.countDown(); }
                    return new JSONObject();
                });
                tasks.add(task);
                dispatch.invoke(gateway, "fixture-" + i, new Object(), task);
            }
            check(entered.await(2, TimeUnit.SECONDS), "four billing tasks reached the executor");
            FutureTask<JSONObject> extra = new FutureTask<>(JSONObject::new);
            try {
                dispatch.invoke(gateway, "overflow", new Object(), extra);
                throw new AssertionError("billing executor exceeded four concurrent tasks");
            } catch (java.lang.reflect.InvocationTargetException e) {
                check(e.getCause() instanceof RejectedExecutionException, "fifth request rejected");
            }
            gateway.stop();
            check(interrupted.await(2, TimeUnit.SECONDS), "gateway stop interrupted all billing workers");
            for (FutureTask<?> task : tasks) check(task.isCancelled(), "in-flight billing wait released");
            check(!extra.isDone(), "rejected work was not scheduled");
        } finally { gateway.stop(); }
    }

    static void manyAccountsBoundedConcurrencyAndPartialTimeout() throws Exception {
        // 1) Drive the WorkBuddy meter, paid/free package and first nickname paths for all 36 accounts.
        JSONArray many = new JSONArray();
        for (int i = 0; i < 36; i++) {
            many.put(WorkBuddyAllowanceRegressionTest.account("wb-" + i).put("nickname", ""));
        }
        JSONObject wbProvider = new JSONObject().put("id", "workbuddy").put("enabled", true)
                .put("accountRouting", "pace").put("accounts", many);
        JSONObject cfg = new JSONObject().put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("providers", new JSONArray().put(wbProvider));
        GatewayServer gateway = RoutingSetupOfflineTest.server(cfg);
        try {
            java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger summaries = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger paid = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger free = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger nicknames = new java.util.concurrent.atomic.AtomicInteger();
            gateway.setVendorConnectionsForTests(url -> {
                try {
                    return new WorkBuddyAllowanceRegressionTest.Conn(url, null) {
                        @Override public int getResponseCode() {
                            String uid = getRequestProperty("X-User-Id");
                            int index = Integer.parseInt(uid.substring("uid-wb-".length()));
                            String path = getURL().getPath();
                            if (WorkBuddyAllowance.SUMMARY.equals(path)) {
                                summaries.incrementAndGet();
                                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                                try { Thread.sleep(80L); }
                                catch (InterruptedException e) { Thread.currentThread().interrupt(); return 503; }
                                finally { inFlight.decrementAndGet(); }
                                data = WorkBuddyAllowanceRegressionTest.sum(WorkBuddyAllowanceRegressionTest.pkg(200, 100 - index, 100 + index));
                            } else if (WorkBuddyAllowance.ACCOUNTS.equals(path)) {
                                nicknames.incrementAndGet();
                                data = new JSONObject().put("accounts", new JSONArray().put(new JSONObject()
                                        .put("uid", uid).put("nickname", "Synthetic " + index)));
                            } else if (path.endsWith("-paid-packages") || path.endsWith("-free-packages")) {
                                (path.endsWith("-paid-packages") ? paid : free).incrementAndGet();
                                data = new JSONObject().put("Accounts", new JSONArray());
                            } else {
                                throw new AssertionError("unexpected WorkBuddy path " + path);
                            }
                            return 200;
                        }
                    };
                } catch (Exception e) { throw new IOException(e); }
            });
            long t0 = System.nanoTime();
            NanoHTTPD.Response resp = gateway.serve(request("127.0.0.1", "GET", "fixture-auth", "workbuddy"));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            check(resp.getStatus().getRequestStatus() == 200, "36 accounts status 200");
            JSONObject body = new JSONObject(ResponsesGatewayOfflineTest.read(resp.getData()));
            JSONArray out = body.getJSONArray("accounts");
            check(out.length() == 36, "all 36 accounts returned: " + out.length());
            for (int i = 0; i < 36; i++) {
                JSONObject row = out.getJSONObject(i);
                check(("wb-" + i).equals(row.getString("accountId")), "order preserved at " + i);
                check(row.getJSONObject("allowance").getInt("remaining") == 100 + i, "credits matched at " + i);
                check(("Synthetic " + i).equals(row.getString("displayName")), "nickname matched at " + i);
            }
            check(summaries.get() == 36 && paid.get() == 36 && free.get() == 36 && nicknames.get() == 36,
                    "one summary, paid/free package lookup and nickname per account");
            try (NanoHTTPD.Response retry = gateway.serve(request("127.0.0.1", "GET", "fixture-auth", "workbuddy", "wb-17"))) {
                JSONArray retried = new JSONObject(ResponsesGatewayOfflineTest.read(retry.getData())).getJSONArray("accounts");
                check(retry.getStatus().getRequestStatus() == 200 && retried.length() == 1
                        && "wb-17".equals(retried.getJSONObject(0).getString("accountId")), "filtered retry returns only its target");
            }
            check(summaries.get() == 37 && paid.get() == 37 && free.get() == 37,
                    "filtered retry performs no quota query for the other 35 accounts");
            try (NanoHTTPD.Response missing = gateway.serve(request("127.0.0.1", "GET", "fixture-auth", "workbuddy", "absent"))) {
                check(missing.getStatus().getRequestStatus() == 404 && summaries.get() == 37, "unknown target sends nothing");
            }
            check(peak.get() >= 2 && peak.get() <= 6, "bounded concurrency 2..6, got " + peak.get());
            check(elapsedMs < 2000L, "36 accounts should finish concurrently (<2000ms), got " + elapsedMs + "ms");
            System.out.println("36 synthetic billing accounts, peak=" + peak.get() + ", elapsedMs=" + elapsedMs
                    + ", summaries/paid/free/nicknames=" + summaries.get() + "/" + paid.get() + "/" + free.get() + "/" + nicknames.get());

            // 2) The old transport may ignore interruption until its read returns.
            JSONArray six = new JSONArray();
            for (int i = 0; i < 6; i++) {
                six.put(new JSONObject().put("id", "p-" + i).put("name", "P " + i).put("token", "ptok-" + i));
            }
            wbProvider.put("accounts", six);
            CountDownLatch releaseSlow = new CountDownLatch(1);
            CountDownLatch cancelled = new CountDownLatch(2), oldReadsExited = new CountDownLatch(2);
            java.util.concurrent.atomic.AtomicBoolean retry = new java.util.concurrent.atomic.AtomicBoolean();
            peak.set(0);
            gateway.setBillingTimeoutForTest(700L);
            gateway.setProviderBillingTransportForTest((id, a) -> {
                int idx = Integer.parseInt(a.getString("id").substring(2));
                boolean slow = !retry.get() && (idx == 0 || idx == 3);
                peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                try {
                    if (slow) {
                        while (true) {
                            try {
                                check(releaseSlow.await(5, TimeUnit.SECONDS), "slow fixture was released");
                                break;
                            } catch (InterruptedException expected) { cancelled.countDown(); }
                        }
                    } else if (retry.get()) {
                        Thread.sleep(80L);
                    }
                    return new JSONObject().put("kind", "allowance").put("scope", "account")
                            .put("unit", "credits").put("remaining", slow ? 999 : 50 + idx).put("windows", new JSONArray());
                } finally {
                    inFlight.decrementAndGet();
                    if (slow) oldReadsExited.countDown();
                }
            });
            try {
                NanoHTTPD.Response partialResp = gateway.serve(request("127.0.0.1", "GET", "fixture-auth", "workbuddy"));
                check(partialResp.getStatus().getRequestStatus() == 200, "partial timeout returns 200, got " + partialResp.getStatus().getRequestStatus());
                JSONArray partialOut = new JSONObject(ResponsesGatewayOfflineTest.read(partialResp.getData())).getJSONArray("accounts");
                check(partialOut.length() == 6, "all 6 slots returned on partial timeout");
                for (int i = 0; i < 6; i++) {
                    JSONObject row = partialOut.getJSONObject(i);
                    check(("p-" + i).equals(row.getString("accountId")), "partial order at " + i);
                    if (i == 0 || i == 3) {
                        check("unavailable".equals(row.optString("errorKind")), "slow account marked unavailable at " + i);
                        check(!row.has("allowance"), "slow account has no allowance at " + i);
                    } else {
                        check(row.getJSONObject("allowance").getInt("remaining") == 50 + i, "fast account preserved at " + i);
                    }
                }
                check(cancelled.await(1, TimeUnit.SECONDS) && inFlight.get() == 2, "cancelled reads are still blocked");
                gateway.setBillingTimeoutForTest(0L);
                retry.set(true);
                NanoHTTPD.Response retryResp = gateway.serve(request("127.0.0.1", "GET", "fixture-auth", "workbuddy"));
                check(retryResp.getStatus().getRequestStatus() == 200, "immediate retry returns 200 while old reads are blocked");
                JSONArray retryRows = new JSONObject(ResponsesGatewayOfflineTest.read(retryResp.getData())).getJSONArray("accounts");
                check(retryRows.length() == 6, "retry keeps every account");
                for (int i = 0; i < retryRows.length(); i++) {
                    check(retryRows.getJSONObject(i).getJSONObject("allowance").getInt("remaining") == 50 + i, "retry uses fresh result at " + i);
                }
                check(inFlight.get() == 2 && peak.get() <= 6, "old and new rounds share six slots, peak " + peak.get());
            } finally {
                releaseSlow.countDown();
            }
            check(oldReadsExited.await(2, TimeUnit.SECONDS), "previous round released both transport workers");

            // 3) All accounts timing out must still return 504 Billing timed out.
            JSONArray two = new JSONArray()
                    .put(new JSONObject().put("id", "s-0").put("name", "S 0").put("token", "stok-0"))
                    .put(new JSONObject().put("id", "s-1").put("name", "S 1").put("token", "stok-1"));
            wbProvider.put("accounts", two);
            CountDownLatch releaseAll = new CountDownLatch(1);
            gateway.setBillingTimeoutForTest(250L);
            gateway.setProviderBillingTransportForTest((id, a) -> {
                releaseAll.await(5, TimeUnit.SECONDS);
                return null;
            });
            try {
                NanoHTTPD.Response allTimeoutResp = gateway.serve(request("127.0.0.1", "GET", "fixture-auth", "workbuddy"));
                check(allTimeoutResp.getStatus().getRequestStatus() == 504, "all timeout returns 504, got " + allTimeoutResp.getStatus().getRequestStatus());
            } finally {
                releaseAll.countDown();
            }
        } finally {
            gateway.stop();
        }
    }

    public static void main(String[] args) throws Exception {
        JSONObject provider=new JSONObject().put("id","qoder_cn").put("enabled",true)
            .put("models",new JSONArray().put("m").put("unknown"))
            .put("modelMeta",new JSONObject().put("m",new JSONObject().put("price_factor",0)))
            .put("accounts",new JSONArray().put(new JSONObject().put("id","a").put("name","one").put("token","secret-sentinel"))
              .put(new JSONObject().put("id","b").put("name","two")).put(new JSONObject().put("id","off").put("off",true)));
        JSONObject cfg=new JSONObject().put("setup",new JSONObject().put("done",true)).put("server",new JSONObject().put("authKey","fixture-auth"))
            .put("providers",new JSONArray().put(provider));
        GatewayServer server=RoutingSetupOfflineTest.server(cfg);
        String before=cfg.toString();
        server.setProviderBillingTransportForTest((id,a)-> { if(a.optString("id").equals("b")) throw new Exception("secret-sentinel");
            return new JSONObject().put("kind","allowance").put("scope","account").put("unit","credits").put("remaining",0).put("windows",new JSONArray()).put("observedAt",1).put("secret", "secret-sentinel"); });
        NanoHTTPD.Response response=server.serve(request("127.0.0.1","GET","fixture-auth","qoder_cn"));
        String body=ResponsesGatewayOfflineTest.read(response.getData()); JSONObject json=new JSONObject(body);
        check(response.getStatus().getRequestStatus()==200,"status");
        check(!body.contains("secret-sentinel"),"no secrets");
        check(json.getJSONObject("models").getJSONObject("m").getJSONObject("billing").getDouble("value")==0,"zero rate");
        check(!json.getJSONObject("models").getJSONObject("unknown").has("billing"),"unknown rate");
        check(json.getJSONArray("accounts").length()==2 && json.getJSONArray("accounts").getJSONObject(0).getJSONObject("allowance").getInt("remaining")==0,"zero and enabled");
        check(json.getJSONArray("accounts").getJSONObject(1).getString("errorKind").equals("unavailable"),"partial failure");
        check(cfg.toString().equals(before),"config unchanged");
        check(server.serve(request("192.168.1.2","GET",null,"qoder_cn")).getStatus().getRequestStatus()==401,"remote auth");
        check(server.serve(request("127.0.0.1","POST","fixture-auth","qoder_cn")).getStatus().getRequestStatus()==405,"GET only");
        check(server.serve(request("192.168.1.2","GET","fixture-auth","qoder_cn")).getStatus().getRequestStatus()==403,"loopback");
        CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1);
        server.setProviderBillingTransportForTest((id,a)-> { entered.countDown(); release.await(); return null; });
        Thread t=new Thread(()->server.serve(request("127.0.0.1","GET","fixture-auth","qoder_cn"))); t.start();
        check(entered.await(5,TimeUnit.SECONDS),"entered");
        check(server.serve(request("127.0.0.1","GET","fixture-auth","qoder_cn")).getStatus().getRequestStatus()==409,"busy");
        release.countDown(); t.join(5000); check(!t.isAlive(),"finished");
        CountDownLatch entered2=new CountDownLatch(1), release2=new CountDownLatch(1);
        server.setProviderBillingTransportForTest((id,a)-> { entered2.countDown(); release2.await(); return new JSONObject().put("kind","allowance").put("scope","account").put("unit","credits").put("remaining",1).put("windows",new JSONArray()); });
        final String[] stale=new String[1]; Thread t2=new Thread(()-> { try { stale[0]=ResponsesGatewayOfflineTest.read(server.serve(request("127.0.0.1","GET","fixture-auth","qoder_cn")).getData()); } catch(Exception e) { throw new RuntimeException(e); } });
        t2.start(); check(entered2.await(5,TimeUnit.SECONDS),"generation entered");
        provider.getJSONArray("accounts").getJSONObject(0).put("token","replacement"); release2.countDown(); t2.join(5000);
        check(stale[0]!=null && !stale[0].contains("\"accountId\":\"a\""),"stale account omitted");
        JSONObject m1=new JSONObject().put("price_factor",1).put("catalogObservedAt",12345), m2=new JSONObject().put("price_factor",2).put("catalogObservedAt",12346);
        JSONObject qa=provider.getJSONArray("accounts").getJSONObject(0), qb=provider.getJSONArray("accounts").getJSONObject(1);
        qa.put("modelMeta",new JSONObject().put("m",m1)); qb.put("modelMeta",new JSONObject().put("m",m2));
        server.setProviderBillingTransportForTest((id,a)->null);
        JSONObject diff=new JSONObject(ResponsesGatewayOfflineTest.read(server.serve(request("127.0.0.1","GET","fixture-auth","qoder_cn")).getData())).getJSONObject("models").getJSONObject("m");
        check(!diff.has("billing") && diff.getString("billingScope").equals("account") && diff.getJSONArray("billingVariants").length()==2,"account rates differ");
        check(diff.getJSONArray("billingVariants").getJSONObject(0).getJSONObject("billing").getLong("observedAt")==12345,"old timestamp preserved");
        // Consecutive calls must not race the previous worker's cleanup.
        for(int repeat=0;repeat<50;repeat++) {
            NanoHTTPD.Response next=server.serve(request("127.0.0.1","GET","fixture-auth","qoder_cn"));
            check(next.getStatus().getRequestStatus()==200,"completed operation left busy: "+repeat);
        }
        m2.put("price_factor",1); JSONObject same=new JSONObject(ResponsesGatewayOfflineTest.read(server.serve(request("127.0.0.1","GET","fixture-auth","qoder_cn")).getData())).getJSONObject("models").getJSONObject("m");
        check(same.getJSONObject("billing").getDouble("value")==1 && !same.has("billingScope"),"same rate");
        JSONObject refreshBefore=new JSONObject().put("id","a").put("token","old").put("refresh","old-r").put("name","same");
        JSONObject refreshAfter=new JSONObject(refreshBefore.toString()).put("token","new").put("refresh","new-r");
        GatewayServer.billingAdoptRefresh(refreshBefore,refreshAfter); check(refreshBefore.getString("token").equals("new"),"safe refresh adopted");
        boolean changed=false; try { GatewayServer.billingAdoptRefresh(refreshBefore,new JSONObject(refreshAfter.toString()).put("name","other")); } catch(IOException expected) { changed=true; }
        check(changed,"identity change rejected");
        JSONObject z=new JSONObject().put("id","zcode").put("enabled",true).put("models",new JSONArray().put("m"))
            .put("accounts",new JSONArray().put(new JSONObject().put("id","z1").put("jwt","fixture-one").put("device","d1")).put(new JSONObject().put("id","z2").put("jwt","fixture-two").put("device","d2")));
        cfg.getJSONArray("providers").put(z); server.setProviderBillingTransportForTest(null);
        ZCodeGiftControl.setTestHooks(null,new ZCodeGiftControl.Transport() {
            public JSONObject summary(String jwt,String device) { return new JSONObject().put("ok",true).put("claimable",new JSONArray()).put("buckets",new JSONArray().put(new JSONObject().put("remaining",jwt.equals("fixture-one")?1:2).put("capabilities",new JSONArray().put("model:m")))); }
            public JSONObject claim(String jwt,String device,String plan) { return new JSONObject(); }
        });
        try {
            JSONObject zs=new JSONObject(ResponsesGatewayOfflineTest.read(server.serve(request("127.0.0.1","GET","fixture-auth","zcode")).getData()));
            check(!zs.getJSONObject("models").getJSONObject("m").has("allowance"),"no merged gift");
            for(int i=0;i<2;i++) { JSONObject w=zs.getJSONArray("accounts").getJSONObject(i).getJSONObject("allowance").getJSONArray("windows").getJSONObject(0);
                check(w.getString("scope").equals("model") && w.getInt("remaining")==i+1,"gift account scope"); }
        } finally { ZCodeGiftControl.setTestHooks(null,null); }
        miniProtocol();
        boundedBillingStop();
        manyAccountsBoundedConcurrencyAndPartialTimeout();
        System.out.println("ProviderBillingGatewayHttpTest passed");
    }
}
