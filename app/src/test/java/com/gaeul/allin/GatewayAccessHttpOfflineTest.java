package com.gaeul.allin;
import com.gaeul.allin.json.*;
import fi.iki.elonen.NanoHTTPD;
public final class GatewayAccessHttpOfflineTest {
 static void check(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
 public static void main(String[] args)throws Exception {
  JSONObject p=new JSONObject().put("id","vendor").put("protocol","openai").put("models",new JSONArray().put("m")).put("keys",new JSONArray().put("fake-key"));
  JSONObject cfg=new JSONObject().put("server",new JSONObject().put("authKey","fixture")).put("setup",new JSONObject().put("done",true)).put("providers",new JSONArray().put(p));
  GatewayServer s=RoutingSetupOfflineTest.server(cfg);
  check(RoutingSetupOfflineTest.status(s,"192.168.1.2","/api/gateway-access","GET","","fixture")==401,"inference key cannot manage");
  NanoHTTPD.Response r=s.serve(RoutingSetupOfflineTest.request("127.0.0.1","/api/gateway-access","GET","",null));
  check(r.getStatus().getRequestStatus()==200 && "no-store".equals(r.getHeader("Cache-Control")),"status and no-store");
  JSONObject body=new JSONObject(new String(r.getData().readAllBytes(),"UTF-8"));
  check(body.getBoolean("ok")&&body.getJSONArray("models").length()==1&&!body.toString().contains("fake-key"),"safe body");
  p.put("enabled",false);
  r=s.serve(RoutingSetupOfflineTest.request("127.0.0.1","/api/gateway-access","GET","",null));
  body=new JSONObject(new String(r.getData().readAllBytes(),"UTF-8"));
  check(body.getJSONArray("models").length()==0,"fresh configuration");
  check(RoutingSetupOfflineTest.status(s,"127.0.0.1","/api/gateway-access","POST","",null)==405,"read only");
  providerDiagnostics(s, p);
  privacySettingsPreserveSavedRules(s, cfg);
  System.out.println("GatewayAccessHttpOfflineTest PASS");
 }

 static void providerDiagnostics(GatewayServer server, JSONObject provider) throws Exception {
  String path = "/api/providers/diagnostics";
  check(RoutingSetupOfflineTest.status(server,"127.0.0.1",path,"GET","","fixture")==401,"diagnostics require management auth on loopback");
  check(RoutingSetupOfflineTest.status(server,"192.168.1.2",path,"GET","",GatewayManagementCredential.get())==403,"diagnostics are loopback only");
  check(RoutingSetupOfflineTest.status(server,"127.0.0.1",path,"POST","",null)==405,"diagnostics are read only");
  try (NanoHTTPD.Response response=server.serve(RoutingSetupOfflineTest.request("127.0.0.1",path,"GET","",null))) {
   check(response.getStatus().getRequestStatus()==200 && "no-store".equals(response.getHeader("Cache-Control")),"diagnostics prevent caching");
   JSONObject initial=responseJson(response).getJSONArray("providers").getJSONObject(0);
   for (String channel : new String[]{"request","quota","renewal","renewalCommit","schedule"}) {
    check("unobserved".equals(initial.getJSONObject(channel).getString("outcome")),"initial "+channel+" is unobserved");
   }
  }

  UsageLedger.Row attempt = new UsageLedger.Row();
  attempt.prov="vendor";
  attempt.requestId="request-secret";
  attempt.credentialId="credential-secret";
  attempt.err="untrusted-body-secret";
  attempt.upstreamErrorCode="upstream-code-secret";
  attempt.status=502;
  attempt.t=2;
  attempt.upstreamHttpStatus=401;
  check(ProviderDiagnostics.requestFailure(attempt)==FailureLayers.Kind.AUTH,"upstream auth survives a translated HTTP status");
  attempt.upstreamHttpStatus=429;
  check(ProviderDiagnostics.requestFailure(attempt)==FailureLayers.Kind.RATE,"upstream rate limit is distinct from auth");
  UsageLedger.Row granular = new UsageLedger.Row();
  granular.status = 400; granular.upstreamHttpStatus = 400;
  granular.upstreamErrorCode = "context_length_exceeded";
  granular.err = "maximum context length exceeded token-secret";
  check(ProviderDiagnostics.requestFailure(granular)==FailureLayers.Kind.CONTEXT_LIMIT,"diagnostic maps context length exceeded");
  granular.upstreamErrorCode = "content_policy";
  granular.err = "safety policy rejection";
  check(ProviderDiagnostics.requestFailure(granular)==FailureLayers.Kind.CONTENT_POLICY,"diagnostic maps content policy");
  granular.status = 499; granular.upstreamHttpStatus = 0; granular.upstreamErrorCode = ""; granular.err = "";
  granular.failurePhase = "downstream_delivery"; granular.transportKind = "cancelled";
  check(ProviderDiagnostics.requestFailure(granular)==FailureLayers.Kind.CANCELLED,"diagnostic maps downstream cancel");
  granular.status = 502; granular.upstreamHttpStatus = 503; granular.transportKind = ""; granular.failurePhase = ""; granular.err = "backend down";
  check(ProviderDiagnostics.requestFailure(granular)==FailureLayers.Kind.UPSTREAM_5XX,"diagnostic maps plain 5xx");
  UsageLedger.Row authWithEof = new UsageLedger.Row();
  authWithEof.status = 502; authWithEof.upstreamHttpStatus = 401; authWithEof.transportKind = "eof";
  check(ProviderDiagnostics.requestFailure(authWithEof)==FailureLayers.Kind.AUTH,"received 401 is not masked by companion eof");
  check(ProviderDiagnostics.requestTransportFailure(authWithEof)==FailureLayers.Kind.NETWORK,"companion eof preserved as independent transport failure");
  UsageLedger.Row forbiddenWithReset = new UsageLedger.Row();
  forbiddenWithReset.status = 502; forbiddenWithReset.upstreamHttpStatus = 403; forbiddenWithReset.transportKind = "reset";
  check(ProviderDiagnostics.requestFailure(forbiddenWithReset)==FailureLayers.Kind.RESTRICTED,"received 403 is not masked by companion reset");
  check(ProviderDiagnostics.requestTransportFailure(forbiddenWithReset)==FailureLayers.Kind.NETWORK,"companion reset preserved as independent transport failure");
  UsageLedger.Row streamDrop = new UsageLedger.Row();
  streamDrop.status = 502; streamDrop.upstreamHttpStatus = 200; streamDrop.transportKind = "eof";
  check(ProviderDiagnostics.requestFailure(streamDrop)==FailureLayers.Kind.NETWORK,"mid-stream 200 eof still reports NETWORK");
  UsageLedger.Row cancelled401 = new UsageLedger.Row();
  cancelled401.status = 499; cancelled401.upstreamHttpStatus = 401; cancelled401.transportKind = "downstream_cancelled";
  check(ProviderDiagnostics.requestFailure(cancelled401)==FailureLayers.Kind.CANCELLED,"explicit cancel still reports CANCELLED");
  UsageLedger.Row localRej = new UsageLedger.Row();
  localRej.status = 400; localRej.upstreamHttpStatus = 0; localRej.transportKind = "local_rejection";
  check(ProviderDiagnostics.requestTransportFailure(localRej)==FailureLayers.Kind.NONE,"local_rejection is not misclassified as transport failure");
  authWithEof.prov="vendor"; authWithEof.attempt=1; authWithEof.t=3;
  server.onLedgerRowRecorded(authWithEof);
  attempt.upstreamHttpStatus=0;
  attempt.transportKind="reset";
  attempt.t=4;
  server.onLedgerRowRecorded(attempt);
  attempt.t=1;
  attempt.transportKind="dns";
  server.onLedgerRowRecorded(attempt);

  ProviderDiagnostics diagnostics=server.providerDiagnostics();
  try (NanoHTTPD.Response rejected=server.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/v1/chat/completions", "POST",
      "{\"model\":\"unmapped-fixture\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}", "fixture"))) {
   check(rejected.getStatus().getRequestStatus()==400,"unmatched inference request reaches the no-candidate path");
  }
  diagnostics.recordQuota("vendor",new JSONArray().put(new JSONObject().put("allowance",new JSONObject())
      .put("accountId","account-secret")),false);
  diagnostics.recordRenewal("vendor",ProviderDiagnostics.Renewal.COMMITTED,FailureLayers.Kind.NONE);
  diagnostics.recordRenewal("vendor",ProviderDiagnostics.Renewal.FAILED,FailureLayers.Kind.AUTH);
  diagnostics.recordSchedule("vendor",ProviderDiagnostics.Schedule.DEFERRED,FailureLayers.Kind.NETWORK);
  provider.put("apiKey","config-secret");
  try (NanoHTTPD.Response response=server.serve(RoutingSetupOfflineTest.request("127.0.0.1",path,"GET","",null))) {
   JSONObject body=responseJson(response);
   JSONObject state=body.getJSONArray("providers").getJSONObject(0);
   check("network".equals(state.getJSONObject("request").getString("failureKind")),"late older row cannot replace the latest network failure");
   check("network".equals(state.getJSONObject("request").getString("transportFailureKind")),"independent transport failure source recorded");
   JSONObject counts=state.getJSONObject("requestCounts");
   check(counts.getInt("totalFailure")>=2 && counts.getInt("upstreamFailure")>=1 && counts.getInt("transportFailure")>=2 && counts.getInt("combinedFailure")>=1,"per-provider total/upstream/transport/combined failure counts recorded: "+counts);
   check("no_candidate".equals(body.getJSONObject("routing").getString("failureKind")),"unattributed route failure has a safe category");
   check("success".equals(state.getJSONObject("quota").getString("outcome")),"observed quota is separate");
   check("auth".equals(state.getJSONObject("renewal").getString("failureKind")),"latest renewal failure remains visible");
   check("committed".equals(state.getJSONObject("renewalCommit").getString("outcome")),"latest durable commit survives later renewal failure");
   check("deferred".equals(state.getJSONObject("schedule").getString("outcome")),"schedule is a separate observation");
   check(!body.toString().contains("-secret") && !body.toString().contains("fake-key"),"diagnostics excludes credential, account, request and raw failure data");
  }
  provider.remove("apiKey");
 }

 static void privacySettingsPreserveSavedRules(GatewayServer server, JSONObject config) throws Exception {
  java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("privacy-settings-");
  java.nio.file.Path file = dir.resolve("config.json");
  java.lang.reflect.Field configFile = GatewayServer.class.getDeclaredField("configFile");
  configFile.setAccessible(true);
  configFile.set(server, file.toFile());
  try {
   java.nio.file.Files.writeString(file, config.toString());
   JSONObject valid = new JSONObject().put("customPatterns", new JSONArray().put("fixture-[0-9]+"));
   try (NanoHTTPD.Response response = privacyRequest(server, valid)) {
    check(response.getStatus().getRequestStatus() == 200, "valid privacy settings saved");
    check(responseJson(response).getBoolean("ok"), "valid settings acknowledged");
   }
   byte[] saved = java.nio.file.Files.readAllBytes(file);
   JSONObject invalid = new JSONObject().put("enabled", false).put("customPatterns", new JSONArray().put("["));
   try (NanoHTTPD.Response response = privacyRequest(server, invalid)) {
    check(response.getStatus().getRequestStatus() == 400, "invalid regex rejected before save");
    check(responseJson(response).getJSONObject("error").getString("message").contains("正则"), "regex error is actionable");
   }
   check(java.util.Arrays.equals(saved, java.nio.file.Files.readAllBytes(file)), "invalid patch preserves durable bytes");
   try (NanoHTTPD.Response response = privacyRequest(server, null)) {
    JSONObject privacy = responseJson(response).getJSONObject("privacy");
    check(privacy.getBoolean("enabled"), "invalid patch preserves active switch");
    PrivacyMasker.Config active = PrivacyMasker.Config.fromJson(privacy);
    check(!PrivacyMasker.maskText("fixture-123", new PrivacyMasker.Session(), active).contains("fixture-123"),
      "previously saved regex still masks");
   }
  } finally {
   java.nio.file.Files.deleteIfExists(file);
   java.nio.file.Files.deleteIfExists(dir);
  }
 }

 static NanoHTTPD.Response privacyRequest(GatewayServer server, JSONObject patch) {
  return server.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/api/privacy", patch == null ? "GET" : "POST",
    patch == null ? "" : new JSONObject().put("privacy", patch).toString(), null));
 }

 static JSONObject responseJson(NanoHTTPD.Response response) throws Exception {
  return new JSONObject(new String(response.getData().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
 }
}
