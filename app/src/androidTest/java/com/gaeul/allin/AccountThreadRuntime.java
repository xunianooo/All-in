package com.gaeul.allin;

import android.content.Context;
import android.content.ContextWrapper;
import com.gaeul.allin.json.*;
import fi.iki.elonen.NanoHTTPD;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Exercises the installed gateway and records the credential at the loopback upstream. */
final class AccountThreadRuntime {
    static String run(Context context) throws Exception {
        StringBuffer sent=new StringBuffer();
        NanoHTTPD upstream=new NanoHTTPD("127.0.0.1",0) {
            @Override public Response serve(IHTTPSession request) {
                try {request.parseBody(new HashMap<>());} catch(Exception invalid){throw new AssertionError(invalid);}
                String auth=request.getHeaders().get("authorization");
                if(!Arrays.asList("Bearer fixture-A","Bearer fixture-B","Bearer fixture-C").contains(auth))
                    return newFixedLengthResponse(Response.Status.UNAUTHORIZED,"text/plain","unexpected fixture account");
                sent.append(auth.charAt(auth.length()-1));
                return newFixedLengthResponse(Response.Status.OK,"application/json","{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
            }
        };
        upstream.start(5000,true);
        GatewayServer gateway=null;
        try {
            File dir=new File(context.getFilesDir(),"account-threads-"+UUID.randomUUID());
            if(!dir.mkdirs())throw new IOException("fixture directory");
            Context isolated=new ContextWrapper(context){@Override public File getFilesDir(){return dir;} @Override public Context getApplicationContext(){return this;}};
            JSONArray accounts=new JSONArray();
            for(String id:Arrays.asList("A","B","C"))accounts.put(new JSONObject().put("id",id).put("enabled",true).put("token","fixture-"+id));
            JSONObject provider=new JSONObject().put("id","fixture-pool").put("protocol","openai").put("baseUrl","http://127.0.0.1:"+upstream.getListeningPort()+"/v1").put("models",new JSONArray().put("m")).put("accounts",accounts);
            JSONObject config=new JSONObject().put("setup",new JSONObject().put("done",true)).put("server",new JSONObject().put("authKey","test-local")).put("providers",new JSONArray().put(provider));
            try(OutputStream out=new FileOutputStream(new File(dir,"config.json"))){out.write(config.toString().getBytes(StandardCharsets.UTF_8));}
            gateway=new GatewayServer(isolated,0);
            gateway.start(5000,true);
            String[] children={null,"one",null,"two","one",null};
            for(int i=0;i<children.length;i++) {
                JSONObject body=new JSONObject().put("model","fixture-pool/m").put("messages",new JSONArray().put(new JSONObject().put("role","user").put("content","hello")));
                HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+gateway.getListeningPort()+"/v1/chat/completions").openConnection();
                try {
                    c.setConnectTimeout(3000);c.setReadTimeout(10000);c.setRequestMethod("POST");c.setDoOutput(true);
                    c.setRequestProperty("Authorization","Bearer test-local");c.setRequestProperty("Content-Type","application/json");
                    c.setRequestProperty("x-session-id",i==5?"fresh":"parent");
                    if(i==4)c.setRequestProperty("x-thread-id",children[i]);
                    else if(children[i]!=null)body.put("thread_id",children[i]);
                    try(OutputStream out=c.getOutputStream()){out.write(body.toString().getBytes(StandardCharsets.UTF_8));}
                    if(c.getResponseCode()!=200)throw new IOException("fixture step "+i+" HTTP "+c.getResponseCode());
                    try(InputStream in=c.getInputStream()){byte[] buf=new byte[1024];while(in.read(buf)!=-1){} }
                } finally {c.disconnect();}
            }
            if(!"ABACBA".contentEquals(sent))throw new AssertionError("unexpected upstream order "+sent);
            return "ACCOUNT_THREADS_PASS upstream="+sent+"\n";
        } finally {if(gateway!=null)gateway.stop();upstream.stop();}
    }
}
