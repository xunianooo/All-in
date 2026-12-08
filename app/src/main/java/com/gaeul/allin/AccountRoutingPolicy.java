package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.*;

/** Provider-local ordering. No credentials, network calls, replay decisions or background loops here.
 * References must be stable opaque account/key identities. Unknown is never exhausted.
 * Quota proportions and expiry pressure follow Magpie's usage/pace split; token fallback uses
 * the existing bounded, atomic recent-usage scheduler (including in-flight reservations).
 */
final class AccountRoutingPolicy {
    static final long FRESH_MS=120000L;
    private final RecentUsageScheduler recent;
    private final LinkedHashMap<String,Reading> readings=new LinkedHashMap<>();
    private static final class Reading {
        final String fingerprint; final JSONObject allowance; final long at;
        Reading(String f,JSONObject a,long t){fingerprint=f;allowance=a;at=t;}
    }
    static final class Seat {
        final String ref, fingerprint;
        Seat(String ref,String fingerprint){this.ref=ref;this.fingerprint=fingerprint;}
    }
    AccountRoutingPolicy(){recent=new RecentUsageScheduler();}
    AccountRoutingPolicy(RecentUsageScheduler.Clock clock){recent=new RecentUsageScheduler(clock);}
    static boolean valid(String mode){return "rotate".equals(mode)||"usage".equals(mode)||"pace".equals(mode);}
    static String mode(JSONObject provider){String m=provider==null?"rotate":provider.optString("accountRouting","rotate");return valid(m)?m:"rotate";}
    synchronized void observe(Seat seat,JSONObject allowance,long now){
        if(allowance==null){readings.remove(seat.ref);return;}
        if(readings.size()>=512&&!readings.containsKey(seat.ref))readings.remove(readings.keySet().iterator().next());
        readings.put(seat.ref,new Reading(seat.fingerprint,new JSONObject(allowance.toString()),now));
    }
    private JSONObject fresh(Seat seat,long now){
        Reading r=readings.get(seat.ref);
        if(r==null||!r.fingerprint.equals(seat.fingerprint)||now<r.at||now-r.at>FRESH_MS)return null;
        return r.allowance;
    }
    private static Double nonnegative(Object value){
        if(!(value instanceof Number))return null;
        double n=((Number)value).doubleValue();return Double.isFinite(n)&&n>=0?n:null;
    }
    /** Numeric seconds/ms and strictly parsed vendor dates; never a credential expiry. */
    static long time(Object raw){
        if(raw instanceof Number){double n=((Number)raw).doubleValue();if(!Double.isFinite(n)||n<=0||n>Long.MAX_VALUE/2d)return 0;return (long)(n<1e12?n*1000:n);}
        if(!(raw instanceof String))return 0;
        String s=((String)raw).trim();if(s.length()>64)return 0;
        if(s.matches("[0-9]{10,13}"))try{return time(Long.valueOf(s));}catch(Exception e){return 0;}
        String[] formats={"yyyy-MM-dd'T'HH:mm:ss.SSSXXX","yyyy-MM-dd'T'HH:mm:ssXXX","yyyy-MM-dd HH:mm:ss","yyyy-MM-dd"};
        for(String f:formats){SimpleDateFormat parser=new SimpleDateFormat(f,Locale.US);parser.setLenient(false);parser.setTimeZone(TimeZone.getTimeZone("GMT+08:00"));ParsePosition pos=new ParsePosition(0);Date d=parser.parse(s,pos);if(d!=null&&pos.getIndex()==s.length())return d.getTime();}
        return 0;
    }
    static Double remainingPercent(JSONObject a,String model,long now){
        if(a==null)return null;
        JSONArray windows=windows(a,model); Double least=null;
        Double whole=nonnegative(a.opt("total")),remaining=nonnegative(a.opt("remaining"));
        if(whole!=null&&whole>0&&remaining!=null&&remaining<=whole)least=100*remaining/whole;
        for(int i=0;windows!=null&&i<windows.length();i++){
            JSONObject w=windows.optJSONObject(i);if(w==null||w.optBoolean("aside",false)||!applies(w,model))continue;
            long end=time(w.opt("resetAt"));if(end>0&&end<=now)continue;
            Double n=nonnegative(w.opt("remainingPercent"));
            if(n==null){Double r=nonnegative(w.opt("remaining")),t=nonnegative(w.opt("total"));if(r!=null&&t!=null&&t>0&&r<=t)n=100*r/t;}
            if(n!=null&&n<=100)least=least==null?n:Math.min(least,n);
        }
        return least;
    }
    private static boolean applies(JSONObject w,String model){return !"model".equals(w.optString("scope"))||model.equals(w.optString("name"));}
    private static JSONArray windows(JSONObject a,String model){
        JSONArray pools=a.optJSONArray("modelPools");
        for(int i=0;pools!=null&&i<pools.length();i++){JSONObject p=pools.optJSONObject(i);if(p!=null&&model.toLowerCase(Locale.ROOT).startsWith(p.optString("name").toLowerCase(Locale.ROOT)))return p.optJSONArray("windows");}
        return a.optJSONArray("windows");
    }
    private static final double DEFAULT_SHORT_WINDOW_RATIO = 7.0;

    /** Largest share lost per hour. A stated expiring amount only counts that amount.
     * Unknown amounts never become a made-up expiry. Resets use the stated remainder.
     * When a short throughput window (e.g. 5h) coexists with a longer window, cap the
     * pace by the scaled short-window rate so a nearly exhausted 5h bucket is not hammered.
     */
    static double pressure(JSONObject a,String model,long now){
        if(a==null)return -1;
        JSONArray ws=windows(a,model);double best=-1;
        double longTotal=-1;
        boolean hasShort=false;
        double shortPct=100;
        long shortReset=0;
        double shortTotal=-1;
        Double whole=nonnegative(a.opt("total")),expiring=nonnegative(a.opt("runsOut"));long expiresAt=time(a.opt("runsOutAt"));
        if(whole!=null&&whole>0&&expiring!=null&&expiring>0&&expiresAt>now){
            best=Math.min(100,100*expiring/whole)/Math.max(1,(expiresAt-now)/3600000d);
            longTotal=whole;
        }
        for(int i=0;ws!=null&&i<ws.length();i++){
            JSONObject w=ws.optJSONObject(i);if(w==null||w.optBoolean("aside",false)||!applies(w,model))continue;
            Double total=nonnegative(w.opt("total")),left=nonnegative(w.opt("remaining")),pct=nonnegative(w.opt("remainingPercent"));
            if(pct==null&&total!=null&&total>0&&left!=null&&left<=total)pct=100*left/total;
            if(pct==null||pct>100)continue;
            long reset=time(w.opt("resetAt")),expires=time(w.opt("runsOutAt"));
            Double amount=nonnegative(w.opt("runsOut"));
            String name=w.optString("name","").toLowerCase(Locale.ROOT);
            boolean throughput=name.contains("hour")||name.equals("interval")||name.equals("primary_window")||name.equals("five_hour");
            if(throughput){
                if(reset>now){
                    if(!hasShort || pct<shortPct){
                        hasShort=true;
                        shortPct=pct;
                        shortReset=reset;
                        shortTotal=(total!=null&&total>0)?total:-1;
                    }
                }
                continue;
            }
            if(pct<=0)continue;
            if(expires>now&&amount!=null&&amount>0&&total!=null&&total>0){
                double share=Math.min(pct,100*amount/total);
                double rate=share/Math.max(1,(expires-now)/3600000d);
                if(rate>best){best=rate;longTotal=total;}
            }
            Double outlasts=nonnegative(w.opt("outlasts"));
            double resetShare=outlasts!=null && total!=null && total>0 && left!=null && outlasts<=left
                    ?Math.min(pct,100*(left-outlasts)/total):pct;
            if(resetShare>0&&reset>now&&!(expires==reset&&amount!=null)){
                double rate=resetShare/Math.max(1,(reset-now)/3600000d);
                if(rate>best){best=rate;longTotal=(total!=null&&total>0)?total:-1;}
            }
        }
        if(best>0&&hasShort&&shortReset>now){
            if(shortPct<=0)return -1;
            double ratio=DEFAULT_SHORT_WINDOW_RATIO;
            if(longTotal>0&&shortTotal>0&&longTotal>=shortTotal){
                ratio=Math.max(1.0,Math.min(200.0,longTotal/shortTotal));
            }
            double shortCap=(shortPct/ratio)/Math.max(1.0,(shortReset-now)/3600000d);
            best=Math.min(best,shortCap);
        }
        return best;
    }
    /** Atomic reservation also spreads concurrent first requests before any response exists. */
    synchronized RecentUsageScheduler.Lease select(String mode,List<Seat> seats,String model,long now){
        if(seats.isEmpty())return null;
        List<String> all=new ArrayList<>(),ranked=new ArrayList<>();for(Seat s:seats)all.add(s.ref);
        if("pace".equals(mode)){
            double best=0;
            for(Seat s:seats){
                double p=pressure(fresh(s,now),model,now);
                if(p>0){
                    if(p>best){best=p;ranked.clear();}
                    if(Double.compare(p,best)==0)ranked.add(s.ref);
                }
            }
        }
        if(ranked.isEmpty()){
            // Compare quotas only when every candidate has a fresh reading in this unit.
            // With incomplete coverage use the same token metric for all candidates.
            double most=-1;boolean complete=true;
            for(Seat s:seats){Double n=remainingPercent(fresh(s,now),model,now);if(n==null){complete=false;break;}most=Math.max(most,n);}
            if(complete)for(Seat s:seats){Double n=remainingPercent(fresh(s,now),model,now);if(n>=most-0.5)ranked.add(s.ref);}
        }
        if (ranked.isEmpty()) {
            List<String> nonExhausted = new ArrayList<>();
            for (Seat s : seats) {
                Double n = remainingPercent(fresh(s, now), model, now);
                if (n == null || n > 0.0) nonExhausted.add(s.ref);
            }
            return recent.pickAndReserve(nonExhausted.isEmpty() ? all : nonExhausted);
        }
        return recent.pickAndReserve(ranked);
    }
    /** Read-only fallback ordering for multi-account failover; never reserves in-flight leases. */
    synchronized List<String> orderCandidates(String mode,List<Seat> seats,String model,long now){
        if(seats==null||seats.isEmpty())return Collections.emptyList();
        List<String> all=new ArrayList<>();for(Seat s:seats)all.add(s.ref);
        if("rotate".equals(mode)||seats.size()<2)return all;
        List<String> recentOrder=recent.order(all);
        final Map<String,Integer> recentRank=new HashMap<>();
        for(int i=0;i<recentOrder.size();i++)recentRank.put(recentOrder.get(i),i);
        final Map<String,Double> pressures=new HashMap<>();
        final Map<String,Double> percents=new HashMap<>();
        boolean complete=true;
        for(Seat s:seats){
            JSONObject a=fresh(s,now);
            if("pace".equals(mode)){
                double p=pressure(a,model,now);
                if(p>0)pressures.put(s.ref,p);
            }
            Double pct=remainingPercent(a,model,now);
            if(pct==null)complete=false;
            else percents.put(s.ref,pct);
        }
        final boolean fullCoverage=complete;
        List<String> ordered=new ArrayList<>(all);
        Collections.sort(ordered,(a,b)->{
            if("pace".equals(mode)){
                Double pa=pressures.get(a), pb=pressures.get(b);
                if(pa!=null||pb!=null){
                    if(pa==null)return 1;
                    if(pb==null)return -1;
                    int cmp=Double.compare(pb,pa);
                    if(cmp!=0)return cmp;
                }
            }
            if(fullCoverage){
                long ba=(long)Math.floor(percents.get(a)*2.0);
                long bb=(long)Math.floor(percents.get(b)*2.0);
                int cmp=Long.compare(bb,ba);
                if(cmp!=0)return cmp;
            } else {
                Double pctA=percents.get(a), pctB=percents.get(b);
                boolean exA=pctA!=null&&pctA<=0.0, exB=pctB!=null&&pctB<=0.0;
                if(exA!=exB)return exA?1:-1;
            }
            return Integer.compare(recentRank.getOrDefault(a,Integer.MAX_VALUE),recentRank.getOrDefault(b,Integer.MAX_VALUE));
        });
        return ordered;
    }
    synchronized String basis(List<Seat> seats,String model,long now,String mode){
        if("rotate".equals(mode))return "requests";
        if("pace".equals(mode))for(Seat s:seats)if(pressure(fresh(s,now),model,now)>0)return "expiry";
        boolean all=!seats.isEmpty();for(Seat s:seats)if(remainingPercent(fresh(s,now),model,now)==null)all=false;
        return all?"allowance":"recent_tokens";
    }
}
