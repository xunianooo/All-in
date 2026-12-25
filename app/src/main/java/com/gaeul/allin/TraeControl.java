package com.gaeul.allin;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

/** Lifecycle and account control for the consumer Trae provider. */
public final class TraeControl implements AutoCloseable {
    public interface Host {
        default Object lock() { return this; }
        default long epoch() { return 0; }
        default long accountEpoch(String id) { return epoch(); }
        JSONObject config();
        boolean save(JSONObject config);
        default boolean saveAccountRemoval(JSONObject config) { return save(config); }
        boolean retired();
    }
    private final Host host;
    private final TraeAccounts accounts = new TraeAccounts();
    private volatile boolean closed;
    private final Map<String, Login> flows = new ConcurrentHashMap<>();
    private static final long FLOW_RETENTION = 300000L;
    private static final class Login {
        final TraeAuth.Flow flow;
        JSONObject response;
        Login(TraeAuth.Flow flow) { this.flow=flow; }
    }
    public TraeControl(Host host) {
        if (host==null) throw new IllegalArgumentException("host required");
        this.host=host;
    }
    private static JSONObject copy(JSONObject obj) throws Exception { return new JSONObject(obj.toString()); }
    private void live() throws IOException { if (closed || host.retired()) throw new IOException("Trae control retired"); }
    private static JSONObject provider(JSONObject config) throws IOException {
        JSONArray list=config==null?null:config.optJSONArray("providers"); JSONObject found=null;
        for(int i=0;list!=null && i<list.length();i++) {
            JSONObject p=list.optJSONObject(i);
            if(p!=null && "trae-cn".equals(p.optString("id"))) {
                if(found!=null) throw new IOException("duplicate Trae provider");
                found=p;
            }
        }
        if(found==null) throw new IOException("Trae provider missing");
        return found;
    }
    private static int accountIndex(JSONObject p,String id) throws IOException {
        JSONArray aa=p.optJSONArray("accounts"); int found=-1;
        for(int i=0;aa!=null && i<aa.length();i++) {
            JSONObject a=aa.optJSONObject(i);
            if(a!=null && id.equals(a.optString("id"))) { if(found>=0) throw new IOException("duplicate account id"); found=i; }
        }
        return found;
    }
    private static void rebuild(JSONObject p) throws Exception {
        JSONArray aa=p.optJSONArray("accounts"), keys=new JSONArray(), models=new JSONArray();
        JSONObject meta=new JSONObject(); Set<String> seenKeys=new LinkedHashSet<>(), seenModels=new LinkedHashSet<>();
        for(int i=0;aa!=null && i<aa.length();i++) {
            JSONObject a=aa.optJSONObject(i); if(a==null || !a.optBoolean("enabled",true)) continue;
            String token=a.optString("token",""); if(!token.isEmpty() && seenKeys.add(token)) keys.put(token);
            JSONArray mm=a.optJSONArray("models"); JSONObject am=a.optJSONObject("modelMeta");
            for(int j=0;mm!=null && j<mm.length();j++) {
                String m=mm.optString(j,""); if(m.isEmpty() || !seenModels.add(m)) continue;
                models.put(m); if(am!=null && am.optJSONObject(m)!=null) meta.put(m,copy(am.optJSONObject(m)));
            }
        }
        p.put("keys",keys); p.put("models",models); p.put("modelMeta",meta);
        p.put("status","ported"); p.put("protocol","trae"); p.put("baseUrl",TraeAuth.MODEL_HOST);
    }
    private final TraeAccounts.Store store=new TraeAccounts.Store() {
        public JSONObject current(String id) throws Exception {
            synchronized(host.lock()) {
                live(); JSONObject p=provider(host.config()); if(!p.optBoolean("enabled",true)) return null;
                int i=accountIndex(p,id); JSONObject a=i<0?null:p.optJSONArray("accounts").optJSONObject(i);
                return a==null || !a.optBoolean("enabled",true)?null:copy(a).put("_traeEpoch",host.accountEpoch(id));
            }
        }
        public void replace(String id,JSONObject expected,JSONObject next) throws Exception {
            synchronized(host.lock()) {
                live(); JSONObject p=provider(host.config()); if(!p.optBoolean("enabled",true)) throw new IOException("provider disabled");
                int i=accountIndex(p,id); JSONObject a=i<0?null:p.optJSONArray("accounts").optJSONObject(i);
                JSONObject compare=copy(expected);long epoch=compare.optLong("_traeEpoch",0);compare.remove("_traeEpoch");
                if(a==null || !a.optBoolean("enabled",true) || host.accountEpoch(id)!=epoch || !AccountGenerations.sameExceptLabel(a,compare) || !id.equals(next.optString("id"))) throw new IOException("account changed");
                JSONObject cloned=copy(host.config()); JSONObject target=provider(cloned);
                JSONObject clean=copy(next);clean.remove("_traeEpoch");
                if(a.has("label"))clean.put("label",a.opt("label"));else clean.remove("label");
                target.getJSONArray("accounts").put(i,clean); rebuild(target); live();
                if(!host.save(cloned)) throw new IOException("account save failed");
                next.put("_traeEpoch",host.accountEpoch(id));
            }
        }
    };
    public JSONObject remove(String id) throws Exception {
        if(id==null||id.trim().isEmpty())throw new IllegalArgumentException("accountId required");
        synchronized(host.lock()) {
            live();JSONObject next=copy(host.config()),p=provider(next);
            int removed=AccountPoolPolicy.removeAccounts(p,id);
            if(removed>0) {
                // Rebuild account-scoped models, without discarding independent configured keys.
                JSONArray retainedKeys=p.getJSONArray("keys");rebuild(p);p.put("keys",retainedKeys);
                live();if(!host.saveAccountRemoval(next))throw new IOException("account save failed");
            }
            return new JSONObject().put("ok",true).put("removed",removed>0).put("removedCount",removed);
        }
    }
    public JSONObject lease(String id,RequestContext request) throws Exception {
        return lease(id, request, false, null);
    }
    public JSONObject lease(String id,RequestContext request,boolean force) throws Exception {
        return lease(id, request, force, null);
    }
    public JSONObject lease(String id,RequestContext request,boolean force,String failedToken) throws Exception {
        live(); if(request==null) throw new IllegalArgumentException("request required");
        return accounts.lease(id,store,request.network==null?NetworkPolicy.capture():request.network,request,force,failedToken);
    }
    JSONObject leaseForBilling(String id, RequestContext request, long expectedRevision) throws Exception {
        live();
        return accounts.lease(id, store, request.network, request, false, null, expectedRevision);
    }
    @Override public void close() {
        closed=true;
        accounts.retire();
        // Flow.close can wait for a flow lock. Never wait while the caller holds the host lock.
        Thread cleanup=new Thread(() -> { for(Login entry:flows.values()) entry.flow.close(); flows.clear(); }, "trae-close");
        cleanup.setDaemon(true); cleanup.start();
    }
    private synchronized void prune() {
        long now=System.currentTimeMillis(); Iterator<Login> it=flows.values().iterator();
        while(it.hasNext()) { Login e=it.next(); if(now>e.flow.deadline+FLOW_RETENTION) { e.flow.close(); it.remove(); } }
    }
    private JSONObject flowView(Login entry,boolean resumed) {
        JSONObject view=entry.flow.view();
        view.put("ok",true).put("resumed",resumed);
        return view;
    }
    private synchronized JSONObject init(boolean fresh,String requestedId) throws Exception {
        live(); prune();
        if(fresh) {for(Login e:flows.values())e.flow.close();flows.clear();}
        else if(!requestedId.isEmpty()) {
            Login existing=flows.get(requestedId);
            if(existing==null)return new JSONObject().put("ok",false).put("status","missing")
                    .put("error","原授权记录已失效，请点击重新发起授权；不会自动创建另一条授权");
            return flowView(existing,true);
        }
        for(Login e:flows.values()) if(("pending".equals(e.flow.status)||"binding".equals(e.flow.status)||"validating".equals(e.flow.status)) && System.currentTimeMillis()<e.flow.deadline)
            return flowView(e,true);
        if(flows.size()>=4) throw new IOException("too many login flows");
        TraeAuth.Flow f=TraeAuth.startLogin(NetworkPolicy.capture()); Login entry=new Login(f); flows.put(f.flowId,entry);
        if(closed || host.retired()) { flows.remove(f.flowId); f.close(); throw new IOException("Trae control retired"); }
        return flowView(entry,false);
    }
    private synchronized Login findFlow(String id) throws Exception {
        live(); prune(); Login e=flows.get(id); return e;
    }
    private JSONObject addAccount(JSONObject result) throws Exception {
        synchronized(host.lock()) {
            live(); JSONObject original=provider(host.config()); if(!original.optBoolean("enabled",true)) throw new IOException("provider disabled");
            JSONObject config=copy(host.config()), p=provider(config); JSONArray aa=p.optJSONArray("accounts");
            if(aa==null) { aa=new JSONArray(); p.put("accounts",aa); }
            String uid=result.optString("uid","").trim(); int index=-1;
            if(!uid.isEmpty()) for(int i=0;i<aa.length();i++) {
                JSONObject existing=aa.optJSONObject(i);
                if(existing!=null && uid.equals(existing.optString("uid",""))) { if(index>=0) throw new IOException("duplicate account uid"); index=i; }
            }
            if((!result.optBoolean("bound",false) && !TraeAuth.verifiedBrowserAccount(result)) || !result.optString("refreshState", "").isEmpty()) throw new IOException("account authorization incomplete");
            JSONObject a=copy(result); String id=index<0?"trae_"+UUID.randomUUID():aa.getJSONObject(index).optString("id","");
            if(id.isEmpty()) id="trae_"+UUID.randomUUID();
            a.put("id",id); a.put("generation",UUID.randomUUID().toString()); a.put("enabled",true);
            a.remove("refreshState"); a.remove("models"); a.remove("modelMeta");a.put("addedAt",System.currentTimeMillis());if(a.optString("name","").trim().isEmpty())a.put("name",a.optString("uid","Trae 账号"));
            if(index<0) aa.put(a); else aa.put(index,a);
            rebuild(p); live(); if(!host.save(config)) throw new IOException("account save failed");
            return copy(a);
        }
    }
    private JSONObject syncOne(String id,RequestContext request) throws Exception {
        JSONObject a=lease(id,request); JSONObject data=TraeModels.sync(a,request.network,request);
        request.check(); JSONObject next=copy(a);
        JSONArray models=data.optJSONArray("models"); JSONObject meta=data.optJSONObject("modelMeta");
        if(models==null || models.length()==0 || meta==null) throw new IOException("invalid model catalog");
        for(int i=0;i<models.length();i++)
            if(meta.optJSONObject(models.optString(i))==null)throw new IOException("incomplete model catalog");
        next.put("catalogPartial",data.optBoolean("catalogPartial"));
        next.put("models",new JSONArray(models.toString())); next.put("modelMeta",copy(meta));
        store.replace(id,a,next); return next;
    }
    private JSONObject poll(String id) throws Exception {
        Login entry=findFlow(id);
        if(entry==null)return new JSONObject().put("ok",false).put("status","missing").put("error","授权流程已失效，请重新发起授权");
        synchronized(entry) {
            if(entry.response!=null) return copy(entry.response);
            String status=entry.flow.status;
            if(!"success".equals(status) && !"binding_failed".equals(status)) {
                if("closed".equals(status)) status="failed";
                JSONObject ret=new JSONObject().put("ok",true).put("flowId",id).put("status",status);
                if(!entry.flow.error.isEmpty()) ret.put("error",entry.flow.error);
                if(!entry.flow.errorCode.isEmpty()) ret.put("errorCode",entry.flow.errorCode);
                return ret;
            }
            JSONObject result=entry.flow.takeResult();
            if(result==null) return new JSONObject().put("ok",false).put("flowId",id).put("status","failed").put("error","登录结果不可用，请重新登录");
            try {
                JSONObject a=addAccount(result); String aid=a.optString("id"); boolean synced=false,partial=false;int catalogCount=0;
                String reason="同步未完成";
                try(RequestContext req=new RequestContext("trae-model-sync",NetworkPolicy.capture(),30000)) {
                    for(int attempt=0;attempt<2;attempt++) {
                        try {
                            req.check();
                            JSONObject fresh=syncOne(aid,req);
                            if(!a.optString("generation").equals(fresh.optString("generation")))break;
                            partial=fresh.optBoolean("catalogPartial");catalogCount=fresh.getJSONArray("models").length();synced=true;break;
                        } catch(TraeAuth.Failure failure) {
                            // Retry only read-only catalog requests, never account authorization.
                            reason=catalogProblem(failure);
                            if(!failure.code.matches("empty_catalog|invalid_response|network_error|http_50[234]"))break;
                        } catch(java.net.SocketException | java.net.SocketTimeoutException | java.net.UnknownHostException offline) {
                            reason="网络暂时不可用";
                        }
                        if(attempt==0)req.awaitMillis(450);
                    }
                } catch(InterruptedException stop) { Thread.currentThread().interrupt(); }
                catch(Exception unavailable) { reason="模型同步超时或账号状态已变化"; }
                live(); JSONObject safe=new JSONObject().put("id",aid).put("name",a.optString("name", ""));
                JSONObject ret=new JSONObject().put("ok",true).put("flowId",id).put("status","ready").put("account",safe).put("keyId",aid);
                ret.put("deviceBound",a.optBoolean("bound",false));ret.put("loginMode",a.optBoolean("bound",false)?"device":"browser");
                String hint=a.optBoolean("bound",false)?"":"网页登录已验证；设备绑定未启用，部分功能以 Trae 实际权限为准";
                ret.put("modelsReady",synced).put("modelCount",catalogCount);
                if(partial)hint="仅获取到 SOLO 目录，IDE 目录暂不可用，请稍后同步模型";
                if(!synced) {
                    ret.put("status","catalog-pending");
                    hint="账号已保存，"+reason+"。请重试同步模型，无需重新登录。";
                }
                if(!hint.isEmpty())ret.put("hint",hint);
                entry.response=ret; return copy(ret);
            } catch(Exception failed) {
                entry.response=new JSONObject().put("ok",false).put("flowId",id).put("status","failed").put("error","保存账号失败，请重新登录");
                return copy(entry.response);
            }
        }
    }
    private List<String> accountIds(String requested) throws Exception {
        synchronized(host.lock()) {
            live(); JSONObject p=provider(host.config()); if(!p.optBoolean("enabled",true)) throw new IOException("provider disabled");
            JSONArray aa=p.optJSONArray("accounts"); List<String> ids=new ArrayList<>();
            for(int i=0;aa!=null && i<aa.length();i++) { JSONObject a=aa.optJSONObject(i); if(a==null || !a.optBoolean("enabled",true)) continue;
                String id=a.optString("id",""); if(!id.isEmpty() && (requested.isEmpty() || requested.equals(id))) { if(ids.contains(id)) throw new IOException("duplicate account id"); ids.add(id); }
            }
            if(ids.isEmpty()) throw new IOException("account unavailable"); return ids;
        }
    }
    private static String catalogProblem(Exception error) {
        if(error instanceof TraeAuth.Failure) {
            String code=((TraeAuth.Failure)error).code;
            if(code.matches("http_[0-9]{3}|network_error|outcome_unknown|empty_catalog|invalid_response|models_rejected|response_too_large"))
                return "官方模型目录请求未成功（"+code+"），请检查网络和账号权限后重试";
        }
        if("account changed".equals(error.getMessage()))return "同步时账号已变化，请重新同步";
        if("account save failed".equals(error.getMessage()))return "模型目录保存失败，请检查存储空间";
        if(error instanceof IllegalStateException)return "账号暂不可用，请检查授权状态";
        return "模型目录校验未完成，请稍后重试";
    }
    private JSONObject sync(String id) throws Exception {
        List<String> ids=accountIds(id); int successes=0,failed=0; String problem=""; boolean incomplete=false;
        try(RequestContext req=new RequestContext("trae-model-sync",NetworkPolicy.capture(),60000)) {
            for(String aid:ids) {
                try { req.check(); incomplete |= syncOne(aid,req).optBoolean("catalogPartial"); successes++; }
                catch(Exception e) { req.check(); failed++; problem=catalogProblem(e); }
            }
        }
        synchronized(host.lock()) {
            live(); JSONObject p=provider(host.config()); JSONArray models=p.optJSONArray("models"); if(models==null) models=new JSONArray();
            return new JSONObject().put("ok",successes>0).put("models",new JSONArray(models.toString())).put("count",models.length()).put("partial",failed>0 || incomplete).put("error",successes==0?problem:null).put("succeeded",successes).put("failed",failed);
        }
    }
    private JSONObject checkin(String id,boolean claim) throws Exception {
        if(id.isEmpty()) throw new IllegalArgumentException("accountId required");
        try(RequestContext req=new RequestContext("trae-checkin",NetworkPolicy.capture(),30000)) {
            JSONObject a=lease(id,req), raw=TraeAuth.checkin(a,req.network,req,claim), out=new JSONObject().put("ok",true).put("accountId",id);
            String outcome=raw.optString("outcome","unknown");
            if(!Arrays.asList("status","done","inactive","unknown","ineligible","rejected").contains(outcome)) outcome="unknown";
            out.put("outcome",outcome); JSONObject status=raw.optJSONObject("status");
            if(status!=null) { JSONObject safe=new JSONObject();
                if(status.opt("checked_in") instanceof Boolean) safe.put("checked_in",status.optBoolean("checked_in"));
                for(String key:new String[]{"credits","extra_credits"}) { Object v=status.opt(key); if(v instanceof Number) { double d=((Number)v).doubleValue(); if(!Double.isNaN(d) && !Double.isInfinite(d) && d>=0) safe.put(key,v); } }
                out.put("status",safe);if(safe.has("credits"))out.put("credits",safe.opt("credits")); }
            return out;
        }
    }
    private static String param(Map<String,String> params,String key) { String value=params==null?null:params.get(key); return value==null?"":value.trim(); }
    public JSONObject api(String path,Map<String,String> params,JSONObject body) throws Exception {
        live(); JSONObject b=body==null?new JSONObject():body;
        if("/api/auth/trae-cn/init".equals(path)) return init("1".equals(param(params,"fresh")),param(params,"flowId"));
        if("/api/auth/trae-cn/poll".equals(path)) return poll(param(params,"flowId"));
        if("/api/auth/trae-cn/sync-models".equals(path)) { String id=b.optString("accountId","").trim(); if(id.isEmpty()) id=param(params,"accountId"); return sync(id); }
        if("/api/trae/checkin-status".equals(path)) return checkin(param(params,"accountId"),false);
        if("/api/trae/checkin".equals(path)) return checkin(b.optString("accountId","").trim(),true);
        throw new IllegalArgumentException("unknown Trae API");
    }
}
