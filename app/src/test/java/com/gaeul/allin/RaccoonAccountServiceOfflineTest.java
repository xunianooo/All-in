package com.gaeul.allin;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Queue;
import com.gaeul.allin.json.JSONObject;

public final class RaccoonAccountServiceOfflineTest {
    static class Mock implements RaccoonAccountService.Transport {
        Queue<Object> responses = new ArrayDeque<>(); int calls; String last; boolean desktop;
        public JSONObject request(String method, String path, boolean headers) throws IOException {
            calls++; last=method+" "+path; desktop=headers; Object r=responses.remove();
            if (r instanceof IOException) throw (IOException)r;
            return (JSONObject)r;
        }
        Mock add(String json) { responses.add(new JSONObject(json)); return this; }
        Mock fail(boolean expired) { responses.add(new RaccoonAccountService.Failure("mock",expired)); return this; }
    }
    static void ok(boolean x) { if(!x) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        Mock m=new Mock().add("{\"code\":0,\"data\":{\"available_points\":123.9}}");
        ok(new RaccoonAccountService(m).balance()==123 && m.calls==1);
        m=new Mock().fail(false).add("{\"data\":{\"available_points\":\"9\"}}");
        ok(new RaccoonAccountService(m).balance()==9 && m.calls==2);
        m=new Mock().add("{\"code\":200001}");
        try { new RaccoonAccountService(m).balance(); throw new AssertionError(); } catch(RaccoonAccountService.Failure e) { ok(e.expired && m.calls==1); }
        for (Object daily : new Object[]{519, 0, JSONObject.NULL, false, -1, 1000, "invalid"}) {
            JSONObject response = new JSONObject().put("data", new JSONObject().put("available_points", 950).put("daily_points", daily));
            m = new Mock().add(response.toString());
            RaccoonAccountService.Balance balance = new RaccoonAccountService(m).balanceDetail();
            boolean valid = Integer.valueOf(519).equals(daily) || Integer.valueOf(0).equals(daily);
            ok(balance.available == 950 && m.calls == 1 && (valid ? balance.daily != null && balance.daily == ((Number) daily).longValue() : balance.daily == null));
        }
        m = new Mock().fail(false).add(new JSONObject().put("available_points", 950).put("daily_points", 100).toString());
        ok(new RaccoonAccountService(m).balanceDetail().daily == null && m.calls == 2);
        String old="{\"bill_id\":\"old\",\"created_at\":\"2026-11-07T08:00:00+08:00\",\"points\":10,\"biz_type\":\"daily_grant\"}";
        String fresh="{\"bill_id\":\"new\",\"created_at\":\"2026-11-08T09:00:00+08:00\",\"points\":20,\"biz_type\":\"daily_grant\"}";
        m=new Mock().add("{\"data\":{\"items\":["+old+"]}}").add("{}").add("{\"data\":{\"items\":["+old+","+fresh+","+fresh+"]}}");
        JSONObject r=new RaccoonAccountService(m).checkIn(1794096000000L);
        ok(r.optString("outcome").equals("claimed") && r.optLong("credit")==20 && m.calls==3);
        m = new Mock().add("{\"data\":{\"items\":[" + old + "]}}")
                .add("{\"data\":{\"daily_point_claim\":{\"enabled\":true,\"status\":\"claimable\",\"captcha_token\":\"do-not-display\"}}}");
        r = new RaccoonAccountService(m).checkIn(1794096000000L);
        ok("captcha".equals(r.optString("outcome")) && !r.optBoolean("verified") && !r.optBoolean("claimPossible")
                && "official_daily_claim_required".equals(r.optString("reasonCode")) && !r.has("credit")
                && r.optString("message").contains("官方客户端") && !r.toString().contains("do-not-display")
                && m.calls == 2 && m.last.equals("GET /api/web/office/v3/setting_info"));
        m = new Mock().add("{\"data\":{\"items\":[" + old + "]}}")
                .add("{\"data\":{\"daily_point_claim\":{\"enabled\":true,\"status\":\"claimed\"}}}")
                .add("{\"data\":{\"items\":[" + old + "]}}");
        r = new RaccoonAccountService(m).checkIn(1794096000000L);
        ok("unknown".equals(r.optString("outcome")) && !r.optBoolean("verified") && !r.has("credit") && m.calls == 3);
        m=new Mock().fail(false).fail(false).add("{}");
        ok(new RaccoonAccountService(m).checkIn(1794096000000L).optString("outcome").equals("failed") && !m.desktop && m.calls==2);
        m=new Mock().fail(true).add("{}");
        ok(new RaccoonAccountService(m).checkIn(1794096000000L).optString("outcome").equals("auth_required") && !m.desktop && m.calls==1);
        m=new Mock().add("{\"data\":{\"granted\":true,\"popup\":{\"points\":30}}}");
        r=new RaccoonAccountService(m).claimDesktopOnboarding();
        ok(r.optBoolean("settled") && r.optLong("credit")==30 && m.desktop && m.last.startsWith("POST "));
        m=new Mock().add("{\"code\":1000204}");
        r=new RaccoonAccountService(m).claimDesktopOnboarding();
        ok(r.optBoolean("settled") && !r.optBoolean("granted") && "1000204".equals(r.optString("code")));
        m=new Mock().add("{\"code\":200001}");
        try { new RaccoonAccountService(m).claimDesktopOnboarding(); throw new AssertionError(); }
        catch(RaccoonAccountService.Failure e) { ok(e.expired && m.calls==1); }
        StringBuilder page=new StringBuilder();
        for(int i=0;i<20;i++) { if(i>0) page.append(','); page.append("{\"bill_id\":\"").append(i).append("\"}"); }
        m=new Mock().add("{\"data\":{\"items\":["+page+"]}}").add("{\"data\":{\"items\":["+page+"]}}");
        ok(new RaccoonAccountService(m).checkIn(1794096000000L).optString("outcome").equals("unknown"));
        System.out.println("RaccoonAccountServiceOfflineTest passed");
    }
}
