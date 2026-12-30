package com.gaeul.allin;

import fi.iki.elonen.NanoHTTPD;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.gaeul.allin.json.*;

/** Real loopback HTTP on both sides of the gateway; credentials and upstream are synthetic. */
public final class TraeGatewayHttpTest {
    static final String TOKEN="synthetic-trae-token", AUTH="fixture-auth";
    static final String END="event: token_usage\ndata: {\"prompt_tokens\":4,\"completion_tokens\":2}\n\nevent: request_completion\ndata: {\"status\":\"completed\"}\n\n";
    static void check(boolean b,String msg) { if(!b) throw new AssertionError(msg); }
    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static final class Upstream implements AutoCloseable {
        final ServerSocket server; final Thread thread; final AtomicInteger count=new AtomicInteger();
        /** Answers this fixture saw the gateway close while it was still writing them. */
        final AtomicInteger closedByGateway=new AtomicInteger();
        volatile String mode="ok", body="", path=""; volatile Throwable failure;
        volatile CountDownLatch wrote=new CountDownLatch(1), release=new CountDownLatch(1);
        volatile int failFirst=0;
        private synchronized boolean failing() { if(failFirst>0){failFirst--;return true;} return false; }
        final java.util.List<String> seen=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        final java.util.List<String> seenHeaders=java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        Upstream() throws Exception {
            server=new ServerSocket(0,16,InetAddress.getByName("127.0.0.1"));
            thread=new Thread(()->{while(!server.isClosed()) try { final Socket s=server.accept(); new Thread(()->handle(s)).start(); } catch(IOException e) {if(!server.isClosed()) failure=e;} });
            thread.setDaemon(true); thread.start();
        }
        void handle(Socket s) {
            try(Socket c=s) {
                c.setSoTimeout(10000); InputStream in=c.getInputStream(); ByteArrayOutputStream h=new ByteArrayOutputStream(); int state=0,x;
                while(state<4 && (x=in.read())!=-1) {h.write(x); state=state==0&&x==13?1:state==1&&x==10?2:state==2&&x==13?3:state==3&&x==10?4:0; if(h.size()>65536)throw new IOException("headers");}
                String header=h.toString("UTF-8"); path=header.split(" ")[1]; int len=0;
                for(String line:header.split("\r\n")) if(line.toLowerCase(Locale.ROOT).startsWith("content-length:"))len=Integer.parseInt(line.substring(15).trim());
                byte[] data=new byte[len]; int pos=0,n; while(pos<len && (n=in.read(data,pos,len-pos))!=-1)pos+=n; if(pos!=len)throw new EOFException();
                body=new String(data,StandardCharsets.UTF_8); int index=count.incrementAndGet(); seen.add(body); seenHeaders.add(header); String m=mode;
                if(m.equals("backup-ok") && path.equals("/v1/chat/completions")) {
                    byte[] answer=bytes("{\"id\":\"backup\",\"object\":\"chat.completion\",\"model\":\"fixture\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"backup answer\"},\"finish_reason\":\"stop\"}]}");
                    OutputStream out=c.getOutputStream();
                    out.write(bytes("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "+answer.length+"\r\nConnection: close\r\n\r\n"));
                    out.write(answer);
                    return;
                }
                if(path.equals("/api/ide/v1/get_resource_upload_url") || path.equals("/fixture-image")
                        || path.equals("/api/ide/v1/commit_resource_upload_result")) {
                    JSONObject reply=new JSONObject();
                    if(path.endsWith("get_resource_upload_url")) {
                        check("image".equals(new JSONObject(body).getString("biz_type")),"image upload type");
                        reply.put("upload_hosts",new JSONArray().put("http://127.0.0.1:"+server.getLocalPort()))
                             .put("store_infos",new JSONArray().put(new JSONObject().put("store_uri","fixture-image").put("auth","fixture")))
                             .put("session_key","fixture-session");
                    } else if(path.equals("/fixture-image")) {
                        check(header.startsWith("PUT ") && Arrays.equals(data,bytes("abc")),"uploaded image bytes");
                        check(header.toLowerCase(Locale.ROOT).contains("content-crc32: 352441c2"),"image CRC32");
                    } else {
                        JSONObject commit=new JSONObject(body);
                        check("fixture-session".equals(commit.getString("session_key")) && "fixture-image".equals(commit.getJSONArray("success_oids").getString(0)),"image commit");
                        reply.put("override_resource_id","committed-image");
                    }
                    byte[] json=bytes(reply.toString());
                    OutputStream out=c.getOutputStream();
                    out.write(bytes("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "+json.length+"\r\nConnection: close\r\n\r\n"));
                    out.write(json);
                    return;
                }
                if(path.equals("/api/ide/v1/batch_get_detail_param")) {
                    boolean ide=header.toLowerCase(Locale.ROOT).contains("x-app-version: 3.4.30");
                    int status=ide&&m.equals("catalog-ide-failed")?401:200;
                    byte[] dataOut=status==401?bytes("{\"code\":1001}"):largeCatalog(ide);
                    OutputStream out=c.getOutputStream();
                    out.write(bytes("HTTP/1.1 "+status+" Fixture\r\nContent-Type: application/json\r\n"+(status==200?"Content-Encoding: gzip\r\n":"")+"Content-Length: "+dataOut.length+"\r\nConnection: close\r\n\r\n"));
                    out.write(dataOut);
                    return;
                }
                boolean failing=failing(), wrong=m.equals("wrong4001")||m.equals("wrong4008")||m.equals("mixed1005_4001"), sseWrong=m.equals("sse4001")||m.equals("sse1005")||m.equals("sseusage4001");
                // A failure the plugin reads by the code Trae named rather than by the status that carried
                // it: jw = the answer asks another candidate, jn = it is final. The status is in the name.
                int named=0; Integer namedStatus=null;
                if(m.startsWith("jw")||m.startsWith("jn")) {
                    String[] pieces=m.split("_");
                    namedStatus=Integer.valueOf(Integer.parseInt(pieces[0].substring(2)));
                    named="quota".equals(pieces[1])?0:Integer.parseInt(pieces[1]);
                }
                boolean namedReply=namedStatus!=null && (m.startsWith("jn") || failing);
                boolean answered=m.startsWith("jw") && !failing;
                boolean u002Reject=m.equals("u002-all")||(m.equals("u002-remote")&&body.contains("\"agent_type\":\"solo_agent_remote\""));
                int status=u002Reject?403:namedReply?namedStatus.intValue():wrong&&failing?400:m.equals("401")?401:m.equals("400")?400:200;
                boolean json=u002Reject||namedReply||(wrong&&failing)||m.equals("json")||status!=200;
                String text=namedReply?(named>0?"{\"error\":{\"code\":"+named+",\"message\":\"synthetic function\"}}":"{\"error\":{\"message\":\"quota exceeded\"}}")
                        :u002Reject?"{\"code\":4011,\"message\":\"access_rejected [U002]\"}"
                        :wrong&&failing?"{\"error\":{\"code\":"+(m.equals("wrong4001")?4001:m.equals("mixed1005_4001")?(failFirst==0?4001:1005):4008)+",\"message\":\"synthetic function\"}}"
                        :m.equals("sseusage4001")?(failing?"event: token_usage\ndata: {\"prompt_tokens\":111,\"completion_tokens\":7}\n\nevent: error\ndata: {\"code\":4001,\"message\":\"synthetic function\"}\n\n":"event: output_text_delta\ndata: {\"delta\":\"hello\"}\n\nevent: request_completion\ndata: {\"status\":\"completed\"}\n\n")
                        :sseWrong&&failing?"event: error\ndata: {\"code\":"+(m.equals("sse4001")?4001:1005)+",\"message\":\"synthetic function\"}\n\n"
                        :m.equals("late4001")?"event: output_text_delta\ndata: {\"delta\":\"partial\"}\n\nevent: error\ndata: {\"code\":4001,\"message\":\"synthetic function\"}\n\n"
                        :m.equals("rate")?"event: error\ndata: {\"code\":4011,\"message\":\"requests have exceeded the rate limit\"}\n\nevent: request_completion\ndata: {\"status\":\"completed\"}\n\n"
                        :json?"{\"error\":{\"message\":\"synthetic failure\"}}"
                        :m.equals("truncated")?"event: output_text_delta\ndata: {\"delta\":\"partial\"}\n\n"
                        :m.equals("error")?"event: output_text_delta\ndata: {\"delta\":\"partial\"}\n\nevent: error\ndata: {\"code\":1}\n\n"
                        :m.equals("tool")?"event: tool_call_delta\ndata: {\"index\":0,\"tool_call_id\":\"call_fixture_123\",\"tool_name\":\"mcp_codex_run\",\"arguments_delta\":\"{}\"}\n\n"+END
                        :"event: output_text_delta\ndata: {\"delta\":\"hello\"}\n\n";
                if (m.equals("tool-thinking") || m.equals("thinking-only")) {
                    text = "event: reasoning_delta\ndata: {\"delta\":\"qa-unsigned-thought\"}\n\n";
                    if (m.equals("tool-thinking")) text += "event: tool_call_delta\ndata: {\"index\":0,\"tool_call_id\":\"call_qa_replay\",\"tool_name\":\"mcp_codex_run\",\"arguments_delta\":\"{\\\"number\\\":7}\"}\n\n";
                    text += END;
                }
                if (m.startsWith("format-")) {
                    String content = m.startsWith("format-bad") ? "{\"id\":7}" : m.equals("format-prose") ? "not JSON"
                            : m.equals("format-length") ? "{\"id\":" : "```json\n{\"id\":\"work-12\",\"note\":\"<tool_call>literal</tool_call>\"}\n```";
                    String finish = m.equals("format-length") ? "length" : "stop";
                    text = "event: output_text_delta\ndata: " + new JSONObject().put("delta", content) + "\n\n"
                            + "event: request_completion\ndata: " + new JSONObject().put("status","completed").put("finish_reason", finish) + "\n\n";
                    if (m.equals("format-bad-after-reasoning")) {
                        text = "event: reasoning_delta\ndata: " + new JSONObject().put("delta", "checking format") + "\n\n" + text;
                    }
                }
                OutputStream out=c.getOutputStream(); out.write(bytes("HTTP/1.1 "+status+" Fixture\r\nContent-Type: "+(json?"application/json":"text/event-stream")+"\r\nConnection: close\r\n\r\n"));out.write(bytes(text));out.flush();wrote.countDown();
                if(m.equals("hold")) {release.await(10,TimeUnit.SECONDS); try {out.write(bytes(END));out.flush();}catch(IOException disconnected) {}}
                else if(m.equals("cancel")) {
                    // The answer keeps arriving until the client's own cancellation closes this socket.
                    release.await(15,TimeUnit.SECONDS);
                    try { for(int i=0;i<400;i++){out.write(bytes("event: output_text_delta\ndata: {\"delta\":\"drip\"}\n\n"));out.flush();Thread.sleep(10);} }
                    catch(IOException gatewayClosed) { }
                    boolean closed=false;
                    try { c.setSoTimeout(5000); while(in.read()!=-1) { } closed=true; }
                    catch(SocketTimeoutException stillOpen) { }
                    catch(IOException reset) { closed=true; }
                    if(closed) closedByGateway.incrementAndGet();
                }
                else if(m.equals("ok")||m.equals("u002-remote")||answered||((wrong||sseWrong)&&!failing&&!m.equals("sseusage4001"))) {out.write(bytes(END));out.flush();}
            } catch(Throwable e) {if(!server.isClosed())failure=e;}
        }
        public void close() throws Exception { release.countDown(); server.close();thread.join(3000);if(failure!=null)throw new AssertionError("upstream fixture",failure); }
    }
    static final class Gateway extends NanoHTTPD implements AutoCloseable {
        final GatewayServer inner;
        Gateway(JSONObject config,Path dir,Upstream upstream) throws Exception {
            super("127.0.0.1",0);inner=RoutingSetupOfflineTest.server(config);
            ResponsesGatewayOfflineTest.set(inner,"configFile",dir.resolve("config.json").toFile());
            ResponsesGatewayOfflineTest.set(inner,"groupTurns",new ConcurrentHashMap<String,Integer>());
            Files.write(dir.resolve("config.json"),bytes(config.toString()));
            inner.setTraeOriginForTests("http://127.0.0.1:"+upstream.server.getLocalPort());start(NanoHTTPD.SOCKET_READ_TIMEOUT,true);
        }
        public Response serve(IHTTPSession s){return inner.serve(s);}
        protected boolean useGzipWhenAccepted(Response r){return inner.useGzipWhenAccepted(r);}
        public void close(){stop();inner.retireForRestore();}
    }
    static JSONObject config(Upstream fallback) throws Exception {
        JSONObject meta=new JSONObject().put("function","chat_v3").put("modelName","fixture__dev").put("multimodal",true).put("maxOutput",4096).put("levels",new JSONArray("[\"light\",\"high\"]"));
        JSONObject modelMeta=new JSONObject().put("fixture",meta);
        JSONObject account=TraeDevice.create().put("id","account-fixture").put("generation","generation-fixture").put("token",TOKEN).put("refresh","synthetic-refresh").put("expires",System.currentTimeMillis()+86400000L).put("uid","fixture-uid").put("name","fixture").put("enabled",true).put("models",new JSONArray().put("fixture")).put("modelMeta",modelMeta);
        JSONObject trae=new JSONObject().put("id","trae-cn").put("status","ported").put("protocol","trae").put("enabled",true).put("baseUrl","http://evil.invalid").put("keys",new JSONArray().put(TOKEN)).put("models",new JSONArray().put("fixture")).put("modelMeta",modelMeta).put("accounts",new JSONArray().put(account));
        JSONObject backup=new JSONObject().put("id","backup").put("protocol","openai").put("enabled",true).put("baseUrl","http://127.0.0.1:"+fallback.server.getLocalPort()+"/v1").put("keys",new JSONArray().put("synthetic-backup")).put("models",new JSONArray().put("fixture"));
        return new JSONObject().put("server",new JSONObject().put("authKey",AUTH)).put("setup",new JSONObject().put("done",true)).put("privacy",new JSONObject().put("enabled",false)).put("routing",new JSONObject().put("groupsEnabled",true)).put("failover",new JSONObject().put("enabled",true).put("maxTargets",2).put("maxAttempts",4)).put("providers",new JSONArray().put(trae).put(backup)).put("groups",new JSONArray().put(new JSONObject().put("id","fixture").put("strategy","order").put("targets",new JSONArray().put("trae-cn/fixture").put("backup/fixture"))));
    }
    static JSONObject chat(String model,boolean stream) {return new JSONObject().put("model",model).put("stream",stream).put("messages",new JSONArray().put(new JSONObject().put("role","user").put("content","hello")));}

    static JSONObject catalog(boolean ide) {
        JSONObject shared=new JSONObject().put("config_name","fixture").put("model_detail_list",new JSONArray()
                .put(new JSONObject().put("model_name",ide?"wrong__dev":"fixture__dev")));
        JSONObject hiddenShared=new JSONObject().put("config_name","hidden-shared").put("is_invisible_to_user",!ide);
        JSONArray rows=new JSONArray().put(shared).put(hiddenShared);
        if(ide) {
            rows.put(new JSONObject().put("config_name","hidden-ide").put("is_invisible_to_user",true));
            rows.put(new JSONObject().put("config_name","ide-only").put("model_detail_list",new JSONArray()
                    .put(new JSONObject().put("model_name","ide-only__dev")).put(new JSONObject().put("model_name","ide-only__max")))
                    .put("context_window_tokens",new JSONObject().put("dev",100).put("max",200)));
        }
        return new JSONObject().put("function_configs",new JSONArray().put(new JSONObject()
                .put("function",ide?"solo_agent":"chat_v3").put("config_info_list",rows)));
    }

    static byte[] largeCatalog(boolean ide) throws IOException {
        byte[] catalog=bytes(catalog(ide).put("prompt_fixture","p".repeat(2*1024*1024+1024)).toString());
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(java.util.zip.GZIPOutputStream gzip=new java.util.zip.GZIPOutputStream(out)) { gzip.write(catalog); }
        return out.toByteArray();
    }
    static final class Result {int status;String body;}
    static Result http(Gateway g,String path,String method,JSONObject body,boolean auth) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+path).openConnection(); c.setConnectTimeout(5000);c.setReadTimeout(10000);c.setRequestMethod(method);c.setRequestProperty("Accept-Encoding","identity");if(auth)c.setRequestProperty("Authorization","Bearer "+(path.startsWith("/api/")?GatewayManagementCredential.get():AUTH));
        if(body!=null){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");try(OutputStream o=c.getOutputStream()){o.write(bytes(body.toString()));}}
        Result r=new Result();r.status=c.getResponseCode();InputStream in=r.status>=400?c.getErrorStream():c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream();if(in!=null)try(InputStream i=in){byte[] b=new byte[4096];int n;while((n=i.read(b))!=-1)out.write(b,0,n);}r.body=out.toString("UTF-8");c.disconnect();return r;
    }
    static Result post(Gateway g,String path,JSONObject body) throws Exception{return http(g,path,"POST",body,true);}
    static void successes(Gateway g,Upstream u) throws Exception {
        Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));check(r.status==200&&r.body.contains("hello"),"chat: "+r.status+" "+r.body);check(u.path.equals("/api/agent/v5/generate"),"fixed origin path");
        JSONArray recent=UsageLedger.summary(1,"model").getJSONArray("recent");boolean found=false;for(int i=0;i<recent.length();i++){JSONObject row=recent.getJSONObject(i);if("trae-cn".equals(row.optString("prov"))&&"known".equals(row.optString("usageSource"))){check(row.optInt("in",-1)==4&&row.optInt("out",-1)==2,"usage values");check("unknown".equals(row.optString("cacheSource"))&&row.isNull("cacheRead"),"unknown cache not zero");found=true;break;}}check(found,"known ledger row");
        for(String key:new String[]{"reasoning_effort","reasoningEffort"}) for(boolean streaming:new boolean[]{false,true}) {
            for(String effort:new String[]{"medium","low","high","xhigh"}) {
                int before=u.count.get();Result effortResult=post(g,"/v1/chat/completions",chat("trae-cn/fixture",streaming).put(key,effort));
                check(effortResult.status==200&&u.count.get()==before+1,"effort reaches upstream once: "+key+" "+effort+" "+effortResult.body);
                JSONObject effortWire=new JSONObject(u.body).getJSONObject("run_context").getJSONObject("agent");
                String expected=effort.equals("low")?"light":effort.equals("xhigh")?"extra_high":effort;
                check(expected.equals(effortWire.optString("reasoning_effort")) && expected.equals(effortWire.optString("reasoning_effort_level")),"effort wire mapping "+effort);
                check(!effortWire.has("reasoningEffort"),"no camelCase effort on wire");
                check(!streaming||effortResult.body.contains("[DONE]"),"effort stream terminal");
            }
        }
        int invalidBefore=u.count.get();Result invalidEffort=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false).put("reasoning_effort",7));
        JSONObject invalidAgent=new JSONObject(u.body).getJSONObject("run_context").getJSONObject("agent");
        check(invalidEffort.status==200 && u.count.get()==invalidBefore+1 && !invalidAgent.has("reasoning_effort")
                && !invalidAgent.has("reasoning_effort_level"),"v5 omits non-string effort");
        u.mode="hold";u.wrote=new CountDownLatch(1);u.release=new CountDownLatch(1);
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+"/v1/chat/completions").openConnection();c.setReadTimeout(5000);c.setRequestProperty("Authorization","Bearer "+AUTH);c.setRequestProperty("Content-Type","application/json");c.setDoOutput(true);try(OutputStream o=c.getOutputStream()){o.write(bytes(chat("trae-cn/fixture",true).toString()));}check(c.getResponseCode()==200,"stream status");check("close".equalsIgnoreCase(c.getHeaderField("Connection")),"SSE response must close connection cleanly: "+c.getHeaderField("Connection"));byte[] first=new byte[2048];int n;ByteArrayOutputStream early=new ByteArrayOutputStream();while(!early.toString("UTF-8").contains("hello")){n=c.getInputStream().read(first);check(n>0,"stream ended before content");early.write(first,0,n);check(early.size()<65536,"stream prefix bounded");}check(u.release.getCount()==1,"stream before upstream terminal");u.release.countDown();ByteArrayOutputStream rest=new ByteArrayOutputStream();while((n=c.getInputStream().read(first))!=-1)rest.write(first,0,n);check(rest.toString("UTF-8").contains("[DONE]"),"stream terminal");c.disconnect();u.mode="ok";
        JSONObject image=chat("trae-cn/fixture",false);
        image.getJSONArray("messages").getJSONObject(0).put("content",new JSONArray().put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","data:image/png;base64,YWJj"))));
        int imageBefore=u.count.get();
        r=post(g,"/v1/chat/completions",image);
        check(r.status==200 && u.count.get()==imageBefore+4,"image upload, commit and generation: "+r.body);
        JSONArray parts=new JSONObject(u.body).getJSONObject("input").getJSONObject("user_message").getJSONArray("messages");
        check("committed-image".equals(parts.getJSONObject(1).getString("image_id")) && !u.body.contains("YWJj"),"image referenced by committed ID");
        JSONObject unsupported=chat("trae-cn/fixture",false).put("response_format",new JSONObject().put("type","json_schema"));int before=u.count.get();r=post(g,"/v1/chat/completions",unsupported);check(r.status>=400&&u.count.get()==before,"unsupported parameter local");
        JSONObject badImage=chat("trae-cn/fixture",false);badImage.getJSONArray("messages").getJSONObject(0).put("content",new JSONArray().put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","file:///invalid.png"))));before=u.count.get();r=post(g,"/v1/chat/completions",badImage);check(r.status>=400&&u.count.get()==before,"unsupported image local");
        JSONObject etaHistory=chat("trae-cn/fixture",false);etaHistory.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content","previous answer").put("reasoning_content","previous reasoning")).put(new JSONObject().put("role","user").put("content","next question"));
        r=post(g,"/v1/chat/completions",etaHistory);check(r.status==200,"Eta reasoning history accepted: "+r.body);
        u.mode="tool";JSONObject tools=new JSONObject("{\"model\":\"trae-cn/fixture\",\"messages\":[{\"role\":\"user\",\"content\":\"run\"}],\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"run\",\"parameters\":{\"type\":\"object\"}}}]}");r=post(g,"/v1/chat/completions",tools);check(r.status==200&&r.body.contains("call_fixture_123"),"chat tool id");
        JSONObject an=new JSONObject("{\"model\":\"trae-cn/fixture\",\"max_tokens\":100,\"messages\":[{\"role\":\"user\",\"content\":\"run\"}],\"tools\":[{\"name\":\"run\",\"input_schema\":{\"type\":\"object\"}}]}");r=post(g,"/v1/messages",an);check(r.status==200&&r.body.contains("call_fixture_123"),"anthropic tool id: "+r.status+" "+r.body);
        an.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content",new JSONArray().put(new JSONObject().put("type","tool_use").put("id","call_fixture_123").put("name","run").put("input",new JSONObject())))).put(new JSONObject().put("role","user").put("content",new JSONArray().put(new JSONObject().put("type","tool_result").put("tool_use_id","call_fixture_123").put("content","done"))));u.mode="ok";r=post(g,"/v1/messages",an);check(r.status==200&&u.body.contains("call_fixture_123"),"anthropic tool result roundtrip");u.mode="tool";
        JSONObject responses=new JSONObject("{\"model\":\"trae-cn/fixture\",\"input\":\"run\",\"tools\":[{\"type\":\"function\",\"name\":\"run\",\"parameters\":{\"type\":\"object\"}}]}");r=post(g,"/v1/responses",responses);check(r.status==200&&r.body.contains("call_fixture_123"),"responses tool id: "+r.status+" "+r.body);
        responses.put("input",new JSONArray().put(new JSONObject().put("type","message").put("role","user").put("content","run")).put(new JSONObject().put("type","function_call").put("call_id","call_fixture_123").put("name","run").put("arguments","{}")).put(new JSONObject().put("type","function_call_output").put("call_id","call_fixture_123").put("output","done")));u.mode="ok";r=post(g,"/v1/responses",responses);check(r.status==200&&u.body.contains("call_fixture_123"),"responses tool result roundtrip");
        // A summary turn drops the tools: the past call still goes out, as Trae's text form.
        JSONObject summary=new JSONObject("{\"model\":\"trae-cn/fixture\",\"messages\":[{\"role\":\"user\",\"content\":\"run\"},{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"call_fixture_123\",\"type\":\"function\",\"function\":{\"name\":\"run\",\"arguments\":\"{}\"}}]},{\"role\":\"tool\",\"tool_call_id\":\"call_fixture_123\",\"content\":\"done\"}]}");
        r=post(g,"/v1/chat/completions",summary);check(r.status==200,"tool history without tools: "+r.status+" "+r.body);
        check(u.body.contains("Assistant [tool_call run(call_fixture_123)]: {}")&&u.body.contains("Tool(call_fixture_123): done"),"text form went upstream: "+u.body);
        u.mode="ok";
    }
    static JSONArray messagesBlocks(Result response, boolean stream) throws Exception {
        if (!stream) return new JSONObject(response.body).getJSONArray("content");
        JSONArray blocks = new JSONArray();
        java.util.Map<Integer, StringBuilder> arguments = new java.util.HashMap<>();
        for (String line : response.body.split("\n")) {
            if (!line.startsWith("data: ")) continue;
            JSONObject event = new JSONObject(line.substring(6));
            if ("content_block_start".equals(event.optString("type"))) {
                blocks.put(event.getInt("index"), event.getJSONObject("content_block"));
            } else if ("content_block_delta".equals(event.optString("type"))) {
                int index = event.getInt("index");
                JSONObject delta = event.getJSONObject("delta"), block = blocks.getJSONObject(index);
                if ("input_json_delta".equals(delta.optString("type")))
                    arguments.computeIfAbsent(index, (key) -> new StringBuilder()).append(delta.getString("partial_json"));
                else if ("thinking_delta".equals(delta.optString("type")))
                    block.put("thinking", block.optString("thinking", "") + delta.getString("thinking"));
            }
        }
        for (java.util.Map.Entry<Integer, StringBuilder> arg : arguments.entrySet())
            blocks.getJSONObject(arg.getKey()).put("input", new JSONObject(arg.getValue().toString()));
        return blocks;
    }
    static void replayMessagesTools(Gateway g, Upstream u) throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            JSONObject request = chat("trae-cn/fixture", stream).put("max_tokens", 256)
                    .put("tools", new JSONArray().put(new JSONObject().put("name", "run")
                            .put("input_schema", new JSONObject().put("type", "object"))));
            u.mode = "tool-thinking";
            int before = u.count.get();
            Result first = post(g, "/v1/messages", request);
            check(first.status == 200 && u.count.get() == before + 1, "first Messages request reaches upstream once");
            check(stream ? first.body.contains("event: message_stop") : "tool_use".equals(new JSONObject(first.body).optString("stop_reason")), "tool turn ends correctly");
            JSONArray blocks = messagesBlocks(first, stream);
            JSONObject tool = null;
            for (int i=0; i<blocks.length(); i++) if ("tool_use".equals(blocks.getJSONObject(i).optString("type"))) tool=blocks.getJSONObject(i);
            check(tool != null && "call_qa_replay".equals(tool.optString("id")) && "run".equals(tool.optString("name")) && tool.getJSONObject("input").getInt("number") == 7, "tool identity and exact arguments survive");
            request.getJSONArray("messages").put(new JSONObject().put("role", "assistant").put("content", blocks))
                    .put(new JSONObject().put("role", "user").put("content", new JSONArray().put(new JSONObject()
                            .put("type", "tool_result").put("tool_use_id", tool.getString("id")).put("content", "qa-tool-result-49"))));
            u.mode = "ok";
            Result second = post(g, "/v1/messages", request);
            check(second.status == 200 && u.count.get() == before + 2 && second.body.contains("hello"), "unmodified Messages tool history must replay successfully, stream=" + stream + ", status=" + second.status);
            check(stream ? second.body.contains("event: message_stop") : "end_turn".equals(new JSONObject(second.body).optString("stop_reason")), "tool result completes normally");
            check(u.body.contains("call_qa_replay") && u.body.contains("qa-tool-result-49"), "tool ID and result reach Trae");
            check(blocks.length() == 1 && !first.body.contains("qa-unsigned-thought"), "no unsigned thinking in replayable Messages");
            JSONObject protectedRequest = new JSONObject(request.toString());
            protectedRequest.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
                    .put(new JSONObject().put("type", "thinking").put("thinking", "foreign-native").put("signature", "signed-fixture"));
            check(post(g, "/v1/messages", protectedRequest).status == 400 && u.count.get() == before + 2, "native-only signed history still fails closed on Trae");
            u.mode = "thinking-only";
            Result only = post(g, "/v1/messages", chat("trae-cn/fixture", stream).put("max_tokens", 256));
            check(stream ? only.body.contains("event: error") && !only.body.contains("event: message_stop") : only.status == 502, "suppressed thought alone never becomes successful empty output");
            u.mode = "tool-thinking";
            JSONObject chatTool = chat("trae-cn/fixture", stream).put("tools", new JSONArray().put(new JSONObject().put("type", "function")
                    .put("function", new JSONObject().put("name", "run").put("parameters", new JSONObject().put("type", "object")))));
            Result unchanged = post(g, "/v1/chat/completions", chatTool);
            check(unchanged.status == 200 && unchanged.body.contains("qa-unsigned-thought") && unchanged.body.contains("call_qa_replay"), "Chat still exposes reasoning and tools");
        }
        u.mode = "ok";
        System.out.println("Trae Messages replay: JSON and SSE round trips, native protection and no empty success PASS");
    }
    static void structuredOutput(Gateway gateway, Upstream upstream) throws Exception {
        JSONObject simple = new JSONObject().put("type", "json_object");
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\",\"enum\":[\"work-12\"]},\"note\":{\"type\":\"string\"}},\"required\":[\"id\",\"note\"],\"additionalProperties\":false}");
        JSONObject properties = schema.getJSONObject("properties");
        schema.put("$defs", new JSONObject().put("TicketId", properties.getJSONObject("id")));
        properties.put("id", new JSONObject().put("$ref", "#/$defs/TicketId"));
        JSONObject descriptor = new JSONObject().put("name", "ticket").put("strict", true).put("schema", schema);
        JSONObject strict = new JSONObject().put("type", "json_schema").put("json_schema", descriptor);
        upstream.mode = "format-ok";
        for (JSONObject format : new JSONObject[]{simple, strict}) for (boolean stream : new boolean[]{false, true}) {
            JSONObject request = chat("trae-cn/fixture", stream).put("response_format", format);
            int before = upstream.count.get();
            Result result = post(gateway, "/v1/chat/completions", request);
            check(result.status == 200 && upstream.count.get() == before + 1, "structured format one upstream send: " + result.body);
            JSONObject wire = new JSONObject(upstream.body);
            JSONObject system = wire.getJSONObject("run_context").getJSONObject("base_render_context").getJSONArray("raw_rules").getJSONObject(0);
            check(!wire.has("response_format") && "always_apply".equals(system.getString("rule_type")), "format translated to system rule");
            check(system.getString("content").contains("JSON object"), "format instruction reaches Trae");
            check(result.body.contains("work-12") && result.body.contains("<tool_call>literal") && !result.body.contains("```"), "validated JSON preserved and unfenced: " + result.body);
            if (stream) check(result.body.contains("[DONE]") && result.body.contains("\"finish_reason\":\"stop\""), "valid structured stream terminal");
            else check(new JSONObject(new JSONObject(result.body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")).getString("note").equals("<tool_call>literal</tool_call>"), "structured completion parsed by client");
        }
        JSONObject responses = new JSONObject().put("model", "trae-cn/fixture").put("input", "extract ticket")
                .put("text", new JSONObject().put("format", new JSONObject(descriptor.toString()).put("type", "json_schema")));
        Result result = post(gateway, "/v1/responses", responses);
        check(result.status == 200 && result.body.contains("work-12") && result.body.contains("completed"), "Responses schema route: " + result.body);
        JSONObject anthropic = new JSONObject().put("model", "trae-cn/fixture").put("max_tokens", 512)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "extract ticket")))
                .put("output_config", new JSONObject().put("format", new JSONObject().put("type", "json_schema").put("schema", schema)));
        result = post(gateway, "/v1/messages", anthropic);
        check(result.status == 200 && result.body.contains("work-12"), "Messages schema route: " + result.body);
        upstream.mode = "format-bad";
        for (boolean stream : new boolean[]{false, true}) {
            int before = upstream.count.get();
            result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", stream).put("response_format", strict));
            check(result.status == 502 && upstream.count.get() == before + 1 && result.body.contains("invalid structured output"), "schema mismatch failed before success without replay: " + result.body);
        }
        upstream.mode = "format-bad-after-reasoning";
        int sentBeforeFailure = upstream.count.get();
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", true).put("response_format", strict));
        check(result.status == 200 && upstream.count.get() == sentBeforeFailure + 1
                && result.body.contains("checking format") && result.body.contains("invalid structured output")
                && !result.body.contains("[DONE]") && !result.body.contains("work-12"), "a late format failure is an incomplete stream: " + result.body);
        upstream.mode = "format-prose";
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", false).put("response_format", simple));
        check(result.status == 502 && !result.body.contains("not JSON"), "non-JSON object rejected");
        upstream.mode = "format-length";
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", true).put("response_format", strict));
        check(result.status == 200 && result.body.contains("\"finish_reason\":\"length\"") && result.body.contains("[DONE]"), "length terminal remains visible: " + result.body);
        upstream.mode = "tool";
        JSONObject tool = new JSONObject().put("type", "function").put("function",
                new JSONObject().put("name", "run").put("parameters", new JSONObject().put("type", "object")));
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", true).put("response_format", strict).put("tools", new JSONArray().put(tool)));
        check(result.status == 200 && result.body.contains("call_fixture_123") && result.body.contains("[DONE]"), "tool turn remains valid under strict final format: " + result.body);
        int before = upstream.count.get();
        schema.put("unsupported_constraint", true);
        result = post(gateway, "/v1/chat/completions", chat("trae-cn/fixture", false).put("response_format", strict));
        check(result.status == 400 && upstream.count.get() == before, "unknown constraint rejected before sending");
        upstream.mode = "ok";
    }

    static String sessionRequest(Gateway g, Upstream u, JSONObject request, String session) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+"/v1/chat/completions").openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(10000); c.setRequestProperty("Authorization","Bearer "+AUTH);
        c.setRequestProperty("Content-Type","application/json"); if(session!=null)c.setRequestProperty("x-session-id",session);
        c.setDoOutput(true);try(OutputStream o=c.getOutputStream()){o.write(bytes(request.toString()));}
        int status=c.getResponseCode();try(InputStream in=status>=400?c.getErrorStream():c.getInputStream()){while(in.read()!=-1){}}
        c.disconnect();check(status==200,"session request status "+status);
        JSONObject body=new JSONObject(u.body),turn=body.getJSONObject("turn");
        String id=turn.getString("session_id");
        check(!id.isEmpty()&&id.equals(turn.getString("conversation_id"))&&body.getJSONArray("history_id_list").length()==0,"self-contained v5 turn");
        if(request.getJSONArray("messages").length()>1) {
            String transcript=body.getJSONObject("input").toString();
            check(transcript.contains("answer")&&transcript.contains("next"),"v5 carries history in the transcript");
        }
        return id;
    }
    static void sessions(Path dir, Upstream u, Upstream fallback) throws Exception {
        JSONObject cfg=config(fallback), other=config(fallback);
        other.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).put("id","other-account");
        Path d1=Files.createDirectory(dir.resolve("session-a")), d2=Files.createDirectory(dir.resolve("session-b"));
        try(Gateway a=new Gateway(cfg,d1,u); Gateway b=new Gateway(other,d2,u)) {
            JSONObject first=chat("trae-cn/fixture",false), next=chat("trae-cn/fixture",false);
            next.getJSONArray("messages").put(new JSONObject().put("role","assistant").put("content","answer")).put(new JSONObject().put("role","user").put("content","next"));
            String named=sessionRequest(a,u,first,"conversation-a");
            check(!named.equals(sessionRequest(a,u,next,"conversation-a")),"named session gets a fresh upstream turn");
            check(!named.equals(sessionRequest(a,u,first,"conversation-b")),"named conversations separated");
            check(!named.equals(sessionRequest(b,u,first,"conversation-a")),"accounts separated");
            String fallbackId=sessionRequest(a,u,first,null);
            check(!fallbackId.equals(sessionRequest(a,u,next,null)),"unnamed session gets a fresh upstream turn");
            check(!fallbackId.equals(sessionRequest(b,u,first,null)),"fallback accounts separated");
            JSONObject empty=chat("trae-cn/fixture",false).put("messages",new JSONArray());
            int before=u.count.get();
            check(post(a,"/v1/chat/completions",empty).status==400&&u.count.get()==before,"empty history rejected locally");
            JSONObject blank=chat("trae-cn/fixture",false);blank.getJSONArray("messages").getJSONObject(0).put("content","   ");
            check(!sessionRequest(a,u,blank,null).equals(sessionRequest(a,u,blank,null)),"blank text is random");
            JSONObject imageOnly=chat("trae-cn/fixture",false);imageOnly.getJSONArray("messages").getJSONObject(0).put("content",new JSONArray().put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url","data:image/png;base64,YWJj"))));
            check(!sessionRequest(a,u,imageOnly,null).equals(sessionRequest(a,u,imageOnly,null)),"image-only is random");
            try(Gateway restarted=new Gateway(cfg,d1,u)) {
                check(!named.equals(sessionRequest(restarted,u,next,"conversation-a")),"named history replayed in fresh turn after restart");
                check(!fallbackId.equals(sessionRequest(restarted,u,next,null)),"unnamed history replayed in fresh turn after restart");
            }
        }
    }
    static void failures(Path dir,Upstream u,Upstream backup) throws Exception {
        backup.mode="backup-ok";
        // Each rejection has a separate account so cooldown cannot mask the next send.
        for(String mode:new String[]{"400","truncated","error","json","401","rate"}) {
            JSONObject cfg=config(backup);
            cfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).put("id","failure-"+mode);
            try(Gateway g=new Gateway(cfg,Files.createDirectory(dir.resolve("failure-"+mode)),u)) {
                u.mode=mode;
                int before=u.count.get(),fallback=backup.count.get();
                boolean rate=mode.equals("rate");
                Result r=post(g,"/v1/chat/completions",chat(rate?"trae-cn/fixture":"group/fixture",rate));
                int sends=u.count.get()-before, backups=backup.count.get()-fallback;
                boolean failover=mode.equals("401")||mode.equals("json");
                int expectedStatus=failover?200:rate?429:mode.equals("400")?400:502;
                check(r.status==expectedStatus,"failure status "+mode+" "+r.status+" "+r.body);
                if(failover) check(r.body.contains("backup answer"),"backup completed "+mode);
                check(sends==(mode.equals("400")?3:1),"v5 attempts "+mode+" "+sends);
                check(backups==(failover?1:0),"backup attempts "+mode+" "+backups);
                if(rate) {
                    check(r.body.contains("4011"),"SSE first error mapped before HTTP success");
                    r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
                    check(r.status==429 && u.count.get()==before+1,"account rate cooldown no network");
                } else if(mode.equals("error")) {
                    u.mode="ok";
                    check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200,"admission released after failure");
                }
            }
        }
        u.mode="ok";
        backup.mode="ok";
    }
    static void api(Gateway g,Upstream u,JSONObject config) throws Exception {
        check(RoutingSetupOfflineTest.status(g.inner,"192.168.1.2","/api/auth/trae-cn/init","GET","",null)==401,"init remote auth");Result r=http(g,"/api/auth/trae-cn/init","GET",null,true);check(r.status==200&&new JSONObject(r.body).getString("url").startsWith("https://"),"init URL");
        int before=u.count.get();r=post(g,"/api/trae/checkin",new JSONObject());check(r.status==400,"checkin missing account");
        config.getJSONArray("providers").getJSONObject(0).put("accounts",new JSONArray());r=post(g,"/api/auth/trae-cn/sync-models",new JSONObject());check(r.status>=400||!new JSONObject(r.body).optBoolean("ok",true),"zero account sync fails");check(u.count.get()==before,"control calls no upstream");
        check(post(g,"/api/auth/trae-cn/add",new JSONObject().put("token","synthetic")).status==400,"token-only import rejected");
    }
    /** The code an error names, in a body or in a status: what moves on, what is final, and what is 502. */
    static void verdicts(Path dir,Upstream u,Upstream backup) throws Exception {
        try {
            // HTTP 200 with JSON is a malformed v5 stream. HTTP rejections and SSE
            // errors before content instead take the three-agent path unless account-scoped.
            String[][] cases={{"jw200_4001","502","1"},{"jw200_1005","502","1"},{"jn200_4008","502","1"},
                    {"jn200_1001","502","1"},{"json","502","1"},{"jn400_1001","400","3"},
                    {"jn500_4001","502","3"},{"wrong4001","400","3"},{"sse4001","400","3"},
                    {"jn403_quota","403","1"},{"jn400_4008","429","1"}};
            for(String[] c:cases) for(boolean stream:new boolean[]{false,true})
            try(Gateway g=new Gateway(config(backup),Files.createDirectory(dir.resolve("verdict-"+c[0]+stream)),u)) {
                u.mode=c[0];u.failFirst=3;int before=u.count.get(),fallback=backup.count.get();
                Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",stream));
                check(r.status==Integer.parseInt(c[1]),c[0]+" status "+r.status+" "+r.body);
                check(u.count.get()==before+Integer.parseInt(c[2]),c[0]+" attempts "+(u.count.get()-before));
                if("3".equals(c[2])) checkAgentOrder(u,before);
                check(backup.count.get()==fallback,"no other provider was asked for "+c[0]);
                check(!r.body.contains("计费")&&!r.body.contains("billed"),"no billing claim for "+c[0]);
                check(!r.body.contains(TOKEN)&&!r.body.contains("synthetic function")&&!r.body.contains("fixture-uid"),"no credentials or raw upstream message");
            }
        } finally {
            u.mode="ok";u.failFirst=0;
        }
    }
    private static JSONObject agent(Upstream u,int index) throws Exception {
        return wire(u,index).getJSONObject("run_context").getJSONObject("agent");
    }
    private static void checkAgentOrder(Upstream u,int start) throws Exception {
        String[] order={"solo_agent_remote","solo_agent_lite","chat_v3"};
        for(int i=0;i<order.length;i++) check(order[i].equals(agent(u,start+i).getString("agent_type")),"v5 agent order "+i);
    }
    /** A client that goes away mid-answer: Trae's connection is closed and no other candidate is asked. */
    static void cancel(Path dir,Upstream u,Upstream backup) throws Exception {
        try(Gateway g=new Gateway(config(backup),Files.createDirectory(dir.resolve("cancel")),u)) {
            u.mode="cancel";u.release=new CountDownLatch(1);u.wrote=new CountDownLatch(1);u.closedByGateway.set(0);
            int before=u.count.get(),fallback=backup.count.get();
            Socket client=new Socket("127.0.0.1",g.getListeningPort());
            client.setSoLinger(true,0); client.setSoTimeout(10000);
            try {
                String body=chat("trae-cn/fixture",true).toString();
                byte[] raw=bytes(body);
                OutputStream out=client.getOutputStream();
                out.write(bytes("POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:"+g.getListeningPort()+"\r\nAuthorization: Bearer "+AUTH+"\r\nContent-Type: application/json\r\nAccept-Encoding: identity\r\nContent-Length: "+raw.length+"\r\n\r\n"));
                out.write(raw); out.flush();
                InputStream in=client.getInputStream(); ByteArrayOutputStream seen=new ByteArrayOutputStream(); byte[] b=new byte[1024]; int n;
                while(!seen.toString("UTF-8").contains("hello")) { n=in.read(b); check(n>0,"stream ended before content"); seen.write(b,0,n); check(seen.size()<65536,"stream prefix bounded"); }
            } finally { client.close(); }// linger 0: a reset, so the gateway's next write fails
            u.release.countDown();
            long end=System.currentTimeMillis()+15000L;
            while(u.closedByGateway.get()==0 && System.currentTimeMillis()<end) Thread.sleep(20);
            check(u.closedByGateway.get()==1,"the cancelled answer's Trae connection is closed: "+u.closedByGateway.get());
            check(u.count.get()==before+1,"a cancelled answer asks no other candidate: "+(u.count.get()-before));
            check(backup.count.get()==fallback,"a cancelled answer fails over to nobody");
            u.mode="ok";u.release.countDown();
            check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200,"the gateway serves after a cancelled stream");
        }
    }
    static JSONObject wire(Upstream u,int index) throws Exception { return new JSONObject(u.seen.get(index)); }
    static String identity(String header) {
        StringBuilder out=new StringBuilder();
        for(String line:header.split("\r\n")) { String l=line.toLowerCase(Locale.ROOT);
            if(l.startsWith("authorization:")||l.startsWith("x-cloudide-token:")||l.startsWith("x-ide-token:")||l.startsWith("x-uid:")) out.append(line).append('\n'); }
        return out.toString();
    }
    static String rawStream(Gateway g,JSONObject body) throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+g.getListeningPort()+"/v1/chat/completions").openConnection();
        c.setConnectTimeout(5000);c.setReadTimeout(10000);c.setRequestProperty("Authorization","Bearer "+AUTH);
        c.setRequestProperty("Accept-Encoding","identity");c.setRequestProperty("Content-Type","application/json");c.setDoOutput(true);
        try(OutputStream o=c.getOutputStream()){o.write(bytes(body.toString()));}
        check(c.getResponseCode()==200,"stream status after content");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(InputStream in=c.getInputStream()){byte[] b=new byte[1024];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
        catch(IOException ended) { }
        finally { c.disconnect(); }
        return out.toString("UTF-8");
    }
    /** v5 retries agents before content; account limits stop immediately. */
    static void functions(Path dir,Upstream u,Upstream fallback) throws Exception {
        JSONObject cfg=config(fallback); Path d=Files.createDirectory(dir.resolve("functions"));
        try(Gateway g=new Gateway(cfg,d,u)) {
            u.mode="wrong4001";u.failFirst=1;int before=u.count.get();int seenStart=u.seen.size();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&r.body.contains("hello"),"4001 retried to the next function: "+r.status+" "+r.body);
            check(u.count.get()==before+2,"one retry, no more: "+(u.count.get()-before));
            check(u.seen.size()==seenStart+2,"two attempts recorded");
            JSONObject first=wire(u,seenStart), second=wire(u,seenStart+1);
            check("solo_agent_remote".equals(agent(u,seenStart).getString("agent_type"))&&"solo_agent_lite".equals(agent(u,seenStart+1).getString("agent_type")),"remote then lite");
            for(int i=seenStart;i<seenStart+2;i++) {
                JSONObject a=agent(u,i);
                check("fixture__dev".equals(a.getString("model_name"))&&"fixture".equals(a.getString("config_name")),"same catalog model across agents");
                check(!wire(u,i).has("max_tokens"),"no v3 default limit");
            }
            u.failFirst=1;
            int requestedStart=u.seen.size();
            Result explicit=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false).put("max_tokens",5000));
            check(explicit.status==200 && u.seen.size()==requestedStart+2,"explicit limit survives the same fallback");
            check(!wire(u,requestedStart).has("max_tokens")&&!wire(u,requestedStart+1).has("max_tokens"),"explicit limit stays local");
            check(!first.getJSONObject("turn").getString("agent_run_id").equals(second.getJSONObject("turn").getString("agent_run_id")),"fresh agent run on retry");
            check(first.getJSONObject("input").toString().equals(second.getJSONObject("input").toString()),"the same messages across candidates");
            String auth=identity(u.seenHeaders.get(seenStart));
            String auth2=identity(u.seenHeaders.get(seenStart+1));
            String lower=auth.toLowerCase(Locale.ROOT);
            check(lower.contains("authorization:")&&lower.contains("x-uid:")&&lower.contains("x-ide-token:")&&auth.equals(auth2),"the same account across candidates");
            check(u.seenHeaders.get(seenStart).toLowerCase(Locale.ROOT).contains("connection: close"),"Trae inference disables stale keep-alive reuse");
            u.failFirst=2;before=u.count.get();seenStart=u.seen.size();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&u.count.get()==before+3,"answer on last agent");
            checkAgentOrder(u,seenStart);
            u.failFirst=1;before=u.count.get();seenStart=u.seen.size();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&u.count.get()==before+2,"agent order resets on next request");
            check("solo_agent_remote".equals(agent(u,seenStart).getString("agent_type"))&&"solo_agent_lite".equals(agent(u,seenStart+1).getString("agent_type")),"no remembered v3 function");
            u.failFirst=3;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==400&&u.count.get()==before+3,"candidates bounded to one pass: "+r.status+" "+(u.count.get()-before));
            u.mode="ok";u.failFirst=0;
            check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200,"a rejected function leaves no cooldown");
            u.mode="sse4001";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==200&&r.body.contains("hello")&&r.body.contains("[DONE]"),"a first event that is 4001 is retried before HTTP 200: "+r.status+" "+r.body);
            check(u.count.get()==before+2,"first-event 4001 retried once");
            u.mode="sse1005";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==429&&r.body.contains("1005"),"first-event 1005 signals rate limit: "+r.status+" "+r.body);
            check(u.count.get()==before+1,"first-event 1005 stops agent retries");
            u.mode="ok";u.failFirst=0;before=u.count.get();
            check(post(g,"/v1/chat/completions",chat("trae-cn/fixture",false)).status==200&&u.count.get()==before+1,"a rejected first event leaves no cooldown");
            // A rejected candidate's tokens are never counted: only the function that answered books usage.
            int rowsBeforeUsageTest=UsageLedger.summary(1,"model").getInt("rows");
            u.mode="sseusage4001";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==200&&r.body.contains("[DONE]")&&u.count.get()==before+2,"a used candidate is retried once");
            JSONObject sumAfterUsageTest=UsageLedger.summary(1,"model");
            for(int wait=0;wait<200 && sumAfterUsageTest.getInt("rows")<=rowsBeforeUsageTest;wait++) {
                Thread.sleep(10);
                sumAfterUsageTest=UsageLedger.summary(1,"model");
            }
            JSONArray recent=sumAfterUsageTest.getJSONArray("recent");
            for(int i=0;i<recent.length();i++) { JSONObject row=recent.getJSONObject(i); check(!(row.optInt("in",-1)==111||row.optInt("out",-1)==7),"a rejected candidate's tokens are not booked: "+row); }
            JSONObject booked=recent.getJSONObject(0);
            check("trae-cn".equals(booked.optString("prov"))&&booked.isNull("in")&&booked.isNull("out"),"an answer without usage is not given the rejected candidate's: "+booked);
            u.mode="late4001";u.failFirst=0;before=u.count.get();
            String partial=rawStream(g,chat("trae-cn/fixture",true));
            check(u.count.get()==before+1,"no retry once content was produced: "+(u.count.get()-before));
            check(partial.contains("partial")&&!partial.contains("[DONE]"),"the delivered text is not retracted");
            u.mode="wrong4008";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==429&&u.count.get()==before+1,"4008 is a quota answer, not a wrong function: "+r.status+" "+(u.count.get()-before));
            check(!r.body.contains("resets_at"),"4008 alone does not prove exhaustion");
        }
        try(Gateway g=new Gateway(config(fallback),Files.createDirectory(dir.resolve("credit-confirmed")),u)) {
            Result r; int before;
            long observed=System.currentTimeMillis();
            long midnight=GatewayServer.TraeCredits.nextDay(observed);
            check((midnight+28800000L)%86400000L==0 && midnight>observed,"Beijing midnight");
            JSONObject pack=new JSONObject().put("entitlement_base_info",new JSONObject().put("quota",new JSONObject().put("credits_limit",10)))
                    .put("usage",new JSONObject().put("credits_amount",10));
            JSONArray packs=new JSONArray().put(pack);
            JSONObject usage=new JSONObject().put("user_entitlement_pack_list",packs);
            g.inner.traeCreditSummary("account-fixture",usage,observed);
            check(g.inner.traeCredits().until("account-fixture",observed,false)==0,"no 4008 yet");
            u.mode="wrong4008";u.failFirst=1;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==429 && new JSONObject(r.body).getJSONObject("error").optLong("resets_at")==midnight/1000,"4008 reset "+r.body);
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==429 && u.count.get()==before+1 && g.inner.traeCredits().until("account-fixture",observed,false)==midnight,"no repeated outbound after exhaustion: "+r.body+" sends="+(u.count.get()-before));
            check(g.inner.traeCredits().until("other",observed,true)==0,"isolated per account");
            pack.getJSONObject("usage").put("credits_amount",1);
            g.inner.traeCreditSummary("account-fixture",usage,observed);
            check(g.inner.traeCredits().until("account-fixture",observed,true)==0,"top up clears hold");
            pack.getJSONObject("entitlement_base_info").getJSONObject("quota").put("credits_limit",-1);
            g.inner.traeCreditSummary("account-fixture",usage,observed);
            check(g.inner.traeCredits().until("account-fixture",observed,true)==0,"unlimited");
            g.inner.traeCredits().observe("account-fixture",observed,true);
            check(g.inner.traeCredits().until("account-fixture",midnight,true)==0,"new day clears evidence");
        }
        try(Gateway g=new Gateway(config(fallback),Files.createDirectory(dir.resolve("functions-mixed")),u)) {
            Result r; int before;
            u.mode="sse4001";u.failFirst=3;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==400&&u.count.get()==before+3,"every candidate tried once, then 400: "+r.status+" "+(u.count.get()-before));
            u.mode="mixed1005_4001";u.failFirst=3;before=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            // Unlike SSE 1005, HTTP 400 with code 1005 is retried as an agent rejection.
            check(r.status==400&&u.count.get()==before+3&&r.body.contains("4001"),"last HTTP rejection after two HTTP 400/1005 replies: "+r.status+" "+r.body);
            checkAgentOrder(u,before);
            u.mode="ok";u.failFirst=0;
        }
        JSONObject guarded = config(fallback).put("guard", new JSONObject().put("enabled", true).put("maxOutputTokens", 32));
        try (Gateway g = new Gateway(guarded, Files.createDirectory(dir.resolve("functions-guarded")), u)) {
            for (String outputField : new String[]{"", "max_tokens", "max_completion_tokens"}) {
                u.mode = "wrong4001";
                u.failFirst = 1;
                int start = u.seen.size();
                JSONObject request = chat("trae-cn/fixture", false);
                if (!outputField.isEmpty()) request.put(outputField, 5000);
                Result result = post(g, "/v1/chat/completions", request);
                check(result.status == 200 && u.seen.size() == start + 2, "guarded request follows the same fallback");
                for(int i=start;i<start+2;i++) check(!wire(u,i).has("max_tokens")&&!wire(u,i).has("max_completion_tokens"),
                        "guarded v5 request omits v3 output fields: "+outputField);
            }
        }
        // v5 routes by agent and catalog model, independently of legacy function names.
        JSONObject unknown=config(fallback);
        unknown.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).getJSONObject("modelMeta").getJSONObject("fixture").put("function","future_fn");
        try(Gateway g=new Gateway(unknown,Files.createDirectory(dir.resolve("functions-unknown")),u)) {
            u.mode="ok";u.failFirst=0;int before=u.count.get();int seenStart=u.seen.size();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&u.count.get()==before+1,"an unknown catalog function is still served: "+r.status);
            check(!wire(u,seenStart).has("function")&&"solo_agent_remote".equals(agent(u,seenStart).getString("agent_type")),"unknown v3 function is ignored");
        }
        JSONObject blank=config(fallback);
        blank.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).getJSONObject("modelMeta").getJSONObject("fixture").put("function","");
        try(Gateway g=new Gateway(blank,Files.createDirectory(dir.resolve("functions-blank")),u)) {
            u.mode="ok";u.failFirst=0;int before=u.count.get();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&u.count.get()==before+1&&"fixture__dev".equals(agent(u,before).getString("model_name")),"blank legacy function retains v5 model: "+r.status+" "+r.body);
        }
    }
    static void ideCatalog(Path dir,Upstream u,Upstream fallback) throws Exception {
        String origin="http://127.0.0.1:"+u.server.getLocalPort();
        TraeAuth.setFixtureBase(origin);
        try(Gateway g=new Gateway(config(fallback),Files.createDirectory(dir.resolve("ide")),u)) {
            String path="/api/auth/trae-cn/sync-models";
            int start=u.count.get();
            JSONObject result=new JSONObject(post(g,path,new JSONObject()).body);
            check(result.optBoolean("ok")&&result.getJSONArray("models").toString().equals("[\"fixture\",\"ide-only\",\"ide-only-max\"]"),"shared, visible and hidden results: "+result);
            check(u.count.get()==start+2&&u.seen.get(start).equals(u.seen.get(start+1)),"paired batch bodies");
            checkTraeVersion(u.seenHeaders.get(start),"0.1.69","20260917");
            checkTraeVersion(u.seenHeaders.get(start+1),"3.4.30","20261201");
            for(String name:new String[]{"fixture","ide-only","ide-only-max"}) {
                for(boolean stream:new boolean[]{false,true}) {
                    Result reply=post(g,"/v1/chat/completions",chat("trae-cn/"+name,stream));
                    check(reply.status==200&&reply.body.contains("hello")&&(!stream||reply.body.contains("[DONE]")),"chat complete: "+reply.body);
                    JSONObject request=agent(u,u.seen.size()-1);
                    String wireModel=name.endsWith("-max")?"ide-only__max":name+"__dev";
                    check(request.optString("model_name").equals(wireModel),"correct account model route: "+request);
                    check("solo_agent_remote".equals(request.getString("agent_type"))&&(request.optInt("mode_type")==2)==name.endsWith("-max"),"v5 agent and max mode: "+request);
                    checkTraeVersion(u.seenHeaders.get(u.seenHeaders.size()-1),TraeV5.IDE_VERSION,TraeV5.VERSION_CODE);
                }
            }
            u.mode="catalog-ide-failed";
            start=u.count.get();
            result=new JSONObject(post(g,path,new JSONObject()).body);
            check(result.optBoolean("ok")&&result.getJSONArray("models").toString().equals("[\"fixture\"]"),"optional 401 leaves the SOLO catalog: "+result);
            check(result.optBoolean("partial"),"missing IDE catalog must be visible as partial");
            check(u.count.get()==start+2,"optional 401 does not refresh or retry");
            start=u.count.get();
            String claims=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes("{\"data\":{\"scope\":\"saas\"}}"));
            JSONObject saas=new JSONObject().put("token","e30."+claims+".sig");
            result=TraeModels.sync(saas,NetworkPolicy.capture(),null);
            check(result.getJSONArray("models").toString().equals("[\"fixture\"]")&&u.count.get()==start+1,"SaaS does not use the new IDE path");
        } finally {
            u.mode="ok";
            TraeAuth.setFixtureBase(null);
        }
    }

    /** U002 (HTTP 403 / 4011) is agent-type specific: retry other agents on the same account, cool down only after all fail. */
    static void u002Fallback(Path dir,Upstream u,Upstream fallback) throws Exception {
        JSONObject rescued=config(fallback);
        rescued.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).put("id","u002-remote-account");
        try(Gateway g=new Gateway(rescued,Files.createDirectory(dir.resolve("u002-remote")),u)) {
            u.mode="u002-remote";
            int before=u.count.get(),seenStart=u.seen.size();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",true));
            check(r.status==200&&r.body.contains("hello")&&r.body.contains("[DONE]"),"U002 on remote falls back to lite: "+r.status+" "+r.body);
            check(u.count.get()==before+2,"U002 tries exactly two agents: "+(u.count.get()-before));
            check("solo_agent_remote".equals(agent(u,seenStart).getString("agent_type"))&&"solo_agent_lite".equals(agent(u,seenStart+1).getString("agent_type")),"remote then lite on U002");
            int next=u.count.get();
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==200&&r.body.contains("hello")&&u.count.get()==next+2,"a rescued U002 leaves no account cooldown");
            u.mode="ok";
        }
        JSONObject exhausted=config(fallback);
        exhausted.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0).put("id","u002-all-account");
        try(Gateway g=new Gateway(exhausted,Files.createDirectory(dir.resolve("u002-all")),u)) {
            u.mode="u002-all";
            int before=u.count.get();
            Result r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==429&&u.count.get()==before+3,"all agents rejected with U002 then 429: "+r.status+" "+(u.count.get()-before));
            r=post(g,"/v1/chat/completions",chat("trae-cn/fixture",false));
            check(r.status==429&&u.count.get()==before+3,"all-U002 cooldown blocks repeat without network");
            u.mode="ok";
        }
        System.out.println("Trae U002 agent fallback PASS");
    }

    static void checkTraeVersion(String headers,String version,String code) {
        String lower=headers.toLowerCase(Locale.ROOT);
        for(String prefix:new String[]{"x-app-","x-ide-"}) {
            check(lower.contains(prefix+"version: "+version+"\r\n"),"client version "+prefix);
            check(lower.contains(prefix+"version-code: "+code+"\r\n"),"client version code "+prefix);
        }
    }

    public static void main(String[] args) throws Exception {
        GatewayServer.TraeRateHistory history = new GatewayServer.TraeRateHistory();
        long now=0;
        for(int seconds:new int[]{5,10,20,30,60,120,120}) {
            history.asked(now);
            check(history.refused(now)==seconds,"4011 step "+seconds);
            now+=seconds*1000L;
        }
        history.answered();
        history.asked(now);
        check(history.refused(now)==5,"success resets 4011 streak");
        now+=1_799_999;
        history.asked(now);
        check(history.refused(now)==10,"idle under 30 minutes retains streak");
        now+=1_800_000;
        history.asked(now);
        check(history.refused(now)==5,"30 minutes idle resets 4011 streak");
        Path dir=Files.createTempDirectory("trae-gateway-http");UsageLedger.init(dir.toFile());GatewayManagementCredential.init(dir.toFile());
        try(Upstream u=new Upstream();Upstream fallback=new Upstream()) {
            if(args.length>0 && args[0].equals("--sessions")) sessions(dir,u,fallback);
            else if(args.length>0 && args[0].equals("--functions")) functions(dir,u,fallback);
            else if(args.length>0 && args[0].equals("--verdicts")) verdicts(dir,u,fallback);
            else if(args.length>0 && args[0].equals("--cancel")) cancel(dir,u,fallback);
            else {
                JSONObject cfg=config(fallback);
                try(Gateway g=new Gateway(cfg,dir,u)) {
                    successes(g,u);
                    replayMessagesTools(g,u);
                    structuredOutput(g,u);
                    api(g,u,cfg);
                }
                failures(dir,u,fallback);
                sessions(dir,u,fallback);
                functions(dir,u,fallback);
                u002Fallback(dir,u,fallback);
                verdicts(dir,u,fallback);
                cancel(dir,u,fallback);
                ideCatalog(dir,u,fallback);
            }
        }
        System.out.println("TraeGatewayHttpTest OK");
    }
}
