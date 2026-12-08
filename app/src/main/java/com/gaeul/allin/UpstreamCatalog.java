package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.*;
import java.io.IOException;

/** Catalog-only aliases of the pinned npm declarations. Never clamps a request. */
final class UpstreamCatalog {
    private UpstreamCatalog() {}
    private static Long integer(Object raw) {
        if (!(raw instanceof Number)) return null;
        double n=((Number)raw).doubleValue();
        return Double.isFinite(n) && n>=0 && n==Math.rint(n) && n<=Integer.MAX_VALUE ? (long)n : null;
    }
    private static Object first(JSONObject row,String... names) {
        for(String name:names) if(row.has(name) && !row.isNull(name)) return row.opt(name);
        return null;
    }
    static JSONObject metadata(String provider,JSONObject raw) {
        JSONObject out=new JSONObject(raw.toString());
        JSONObject limit=raw.optJSONObject("limit");
        Object context=null,output=null;
        if("loomy".equals(provider)) {
            context=first(raw,"contextWindow","context_window","context_length");
            output=first(raw,"maxOutput","max_tokens");
        } else if("workbuddy".equals(provider)||"workbuddy-ai".equals(provider)) {
            context=first(raw,"contextWindow","maxInputTokens");
            output=first(raw,"maxOutput","maxOutputTokens");
        } else if("raccoon".equals(provider)) {
            context=first(raw,"contextWindow","context_window","context_length");
            output=first(raw,"maxOutput","maxTokens","max_tokens");
        } else if("qoder_cn".equals(provider)||"qoder".equals(provider)) {
            context=first(raw,"contextWindow","context_length","context_window");
            output=first(raw,"maxOutput","max_output_tokens","maxOutputTokens");
        }
        if(context==null && limit!=null) context=limit.opt("context");
        if(output==null && limit!=null) output=limit.opt("output");
        Long c=integer(context),o=integer(output);
        if(c!=null)out.put("contextWindow",c);
        if(o!=null)out.put("maxOutput",o);
        return out;
    }
    /** CLI order plus server-owned custom: models; never adds local URL/key models. */
    static List<String> workbuddy(JSONObject data,JSONObject metadata) throws IOException {
        JSONArray agents=data.optJSONArray("agents"),rows=data.optJSONArray("models");
        if(agents==null)throw new IOException("WorkBuddy missing agents");
        List<String> ids=new ArrayList<>(); boolean cli=false;
        for(int i=0;i<agents.length();i++) {
            JSONObject agent=agents.optJSONObject(i);
            if(agent==null||!"cli".equals(agent.optString("name")))continue;
            cli=true;JSONArray models=agent.optJSONArray("models");
            if(models==null||models.length()==0)throw new IOException("WorkBuddy empty CLI list");
            for(int k=0;k<models.length();k++) {
                Object raw=models.opt(k);
                if(!(raw instanceof String)||((String)raw).trim().isEmpty())throw new IOException("WorkBuddy invalid model id");
                String id=((String)raw).trim();if(!ids.contains(id))ids.add(id);
            }
        }
        if(!cli||ids.isEmpty())throw new IOException("WorkBuddy no CLI list");
        Map<String,JSONObject> byId=new LinkedHashMap<>();
        for(int i=0;rows!=null&&i<rows.length();i++) {
            JSONObject row=rows.optJSONObject(i);if(row==null)continue;
            String id=row.optString("id","").trim();if(id.isEmpty())continue;
            byId.put(id,row);
            if(id.startsWith("custom:")&&!ids.contains(id))ids.add(id);
        }
        JSONObject staged=new JSONObject();
        Map<String,List<String>> alike=new LinkedHashMap<>();
        for(String id:ids) {
            JSONObject row=byId.get(id);if(row==null)continue;
            JSONObject copy=metadata("workbuddy",row);
            String name=copy.optString("name",id);
            List<String> group=alike.get(name);
            if(group==null){group=new ArrayList<>();alike.put(name,group);}
            group.add(id);
            staged.put(id,copy);
        }
        for(Map.Entry<String,List<String>> entry:alike.entrySet()) {
            List<String> group=entry.getValue();
            if(group.size()<2)continue;
            String base=group.get(0);
            for(String candidate:group) {
                boolean prefixOfAll=true;
                for(String member:group) {
                    if(!member.equals(candidate) && !member.startsWith(candidate+"-")) { prefixOfAll=false; break; }
                }
                if(prefixOfAll) { base=candidate; break; }
            }
            String name=entry.getKey();
            for(String member:group) {
                if(member.equals(base))continue;
                JSONObject copy=staged.optJSONObject(member);
                if(copy==null)continue;
                String suffix=member.startsWith(base+"-")?member.substring(base.length()+1).toUpperCase(Locale.ROOT):member;
                copy.put("name",name+" ("+suffix+")");
            }
        }
        for(Iterator<String> it=staged.keys();it.hasNext();) {String key=it.next();metadata.put(key,staged.opt(key));}
        return ids;
    }

    private static Double workbuddyCreditsOf(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return null;
        if (raw instanceof Number) {
            double n = ((Number) raw).doubleValue();
            return Double.isFinite(n) && n >= 0 ? n : null;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)(?<![a-z0-9])(?:x|×)\\s*([0-9]+(?:\\.[0-9]+)?)(?![0-9.])").matcher(text);
        if (m.find()) {
            try {
                double n = Double.parseDouble(m.group(1));
                if (Double.isFinite(n) && n >= 0) return n;
            } catch (NumberFormatException ignored) { }
        }
        String clean = text.toLowerCase(Locale.ROOT).replaceAll("\\s+credits?$", "").replaceAll("^(?:x|×)", "").replaceAll("(?:x|×)$", "").trim();
        if (clean.isEmpty()) return null;
        try {
            double n = Double.parseDouble(clean);
            return Double.isFinite(n) && n >= 0 ? n : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean workbuddyPromoRunning(JSONObject promo, long nowMs) {
        if (promo == null || !promo.optBoolean("enabled", true)) return false;
        JSONObject schedule = promo.optJSONObject("schedule");
        if (schedule == null) return true;
        long from = AccountRoutingPolicy.time(schedule.opt("validFrom"));
        long until = AccountRoutingPolicy.time(schedule.opt("validUntil"));
        if (from > 0 && from > nowMs) return false;
        if (until > 0 && until <= nowMs) return false;
        return true;
    }

    private static Double workbuddyPromoDiscount(JSONObject promo, Double base) {
        JSONObject discount = promo == null ? null : promo.optJSONObject("discount");
        if (discount == null) return null;
        Double said = workbuddyCreditsOf(discount.opt("discountedCredits"));
        if (said != null) return said;
        Object factorRaw = discount.opt("factor");
        if (factorRaw instanceof Number && base != null) {
            double f = ((Number) factorRaw).doubleValue();
            if (Double.isFinite(f) && f >= 0) return base * f;
        }
        return null;
    }

    /**
     * Applies WorkBuddy modelPromotions pricing rules (opencode-workbuddy-auth 0.2.50+) and
     * workbuddy-ai ^glm- supportsImages=false metadata. Time-windowed (daily) discounts never
     * mark a model as all-day free.
     */
    static void applyWorkBuddyPricing(String provider, String modelId, JSONObject info,
                                      JSONArray promotions, long nowMs) {
        if (info == null || modelId == null || modelId.isEmpty()) return;
        info.remove("workbuddyPromotion");
        info.remove("rateWas");
        if ("workbuddy-ai".equals(provider) && modelId.toLowerCase(Locale.ROOT).startsWith("glm-")) {
            info.put("supportsImages", false);
        }
        Double base = workbuddyCreditsOf(info.opt("credits"));
        List<JSONObject> mine = new ArrayList<>();
        for (int i = 0; promotions != null && i < promotions.length(); i++) {
            JSONObject p = promotions.optJSONObject(i);
            if (p == null || !"discount".equals(p.optString("kind", "")) || !workbuddyPromoRunning(p, nowMs)) continue;
            JSONArray ids = p.optJSONArray("modelIds");
            if (ids == null) continue;
            boolean match = false;
            for (int k = 0; k < ids.length(); k++) {
                if (modelId.equals(ids.optString(k, ""))) { match = true; break; }
            }
            if (match) mine.add(p);
        }
        boolean hasDaily = false;
        boolean nightZero = false;
        for (JSONObject p : mine) {
            JSONObject sched = p.optJSONObject("schedule");
            JSONArray daily = sched == null ? null : sched.optJSONArray("daily");
            if (daily != null && daily.length() > 0) {
                hasDaily = true;
                Double d = workbuddyPromoDiscount(p, base);
                if (d != null && d == 0d) nightZero = true;
            }
        }
        if (hasDaily) {
            info.put("free", false);
            if (base == null || (base == 0d && nightZero)) info.remove("multiplier");
            else info.put("multiplier", base);
            JSONObject promo = new JSONObject().put("mode", "daily");
            if (nightZero) promo.put("nightZero", true);
            if (base != null) promo.put("base", base);
            info.put("workbuddyPromotion", promo);
            return;
        }
        Double bestOff = null;
        for (JSONObject p : mine) {
            Double d = workbuddyPromoDiscount(p, base);
            if (d != null && (bestOff == null || d < bestOff)) bestOff = d;
        }
        if (bestOff != null) {
            info.put("multiplier", bestOff);
            info.put("free", bestOff == 0d);
            if (base != null && base > bestOff) info.put("rateWas", base);
            JSONObject promo = new JSONObject().put("mode", "discount").put("rate", bestOff);
            if (base != null) promo.put("base", base);
            info.put("workbuddyPromotion", promo);
            return;
        }
        if (base != null) {
            info.put("multiplier", base);
            info.put("free", base == 0d);
        }
    }

    /**
     * Extracts image generation/edit models from WorkBuddy /v3/config (models[] and modelPromotions[])
     * and collects all image/video model IDs that must stay excluded from text chat completions.
     */
    static void workbuddyMedia(String providerId, JSONObject data, List<String> imageIds,
                               JSONObject imageMeta, Set<String> excludedMediaIds) {
        if (data == null) return;
        JSONArray rows = data.optJSONArray("models");
        Map<String, JSONObject> discoveredImages = new LinkedHashMap<>();
        Set<String> disabled = new java.util.HashSet<>();
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String id = row.optString("id", "").trim();
            if (id.isEmpty()) continue;
            if (row.optBoolean("disabled", false)) disabled.add(id);
            JSONArray tags = row.optJSONArray("tags");
            boolean isImage = WorkBuddyImages.hasImageTag(tags) || WorkBuddyImages.isKnownImageModel(id);
            boolean isVideo = WorkBuddyImages.hasVideoTag(tags) || WorkBuddyImages.isKnownVideoModel(id);
            if (isImage || isVideo) {
                if (excludedMediaIds != null) excludedMediaIds.add(id);
            }
            if (isImage && !row.optBoolean("disabled", false) && WorkBuddyImages.allowedForProvider(providerId, id)) {
                JSONObject copy = new JSONObject(row.toString());
                copy.put("media_type", "image");
                String name = copy.optString("name", copy.optString("displayName", copy.optString("display_name", id))).trim();
                copy.put("name", name.isEmpty() ? id : name);
                copy.put("display_name", copy.optString("name", id));
                discoveredImages.put(id, copy);
            }
        }
        JSONArray promos = data.optJSONArray("modelPromotions");
        for (int i = 0; promos != null && i < promos.length(); i++) {
            JSONObject promo = promos.optJSONObject(i);
            if (promo == null) continue;
            String id = promo.optString("id", "").trim();
            if (id.isEmpty()) continue;
            JSONArray tags = promo.optJSONArray("tags");
            boolean isImage = WorkBuddyImages.hasImageTag(tags) || WorkBuddyImages.isKnownImageModel(id);
            boolean isVideo = WorkBuddyImages.hasVideoTag(tags) || WorkBuddyImages.isKnownVideoModel(id);
            if (isImage || isVideo) {
                if (excludedMediaIds != null) excludedMediaIds.add(id);
            }
            if (isImage && !disabled.contains(id) && !promo.optBoolean("disabled", false)
                    && WorkBuddyImages.allowedForProvider(providerId, id) && !discoveredImages.containsKey(id)) {
                String name = promo.optString("name", id).trim();
                JSONObject copy = new JSONObject()
                        .put("id", id)
                        .put("name", name.isEmpty() ? id : name)
                        .put("display_name", name.isEmpty() ? id : name)
                        .put("media_type", "image");
                if (tags != null) copy.put("tags", tags);
                discoveredImages.put(id, copy);
            }
        }
        for (Map.Entry<String, JSONObject> entry : discoveredImages.entrySet()) {
            if (disabled.contains(entry.getKey())) continue;
            if (imageIds != null && !imageIds.contains(entry.getKey())) imageIds.add(entry.getKey());
            if (imageMeta != null && !imageMeta.has(entry.getKey())) imageMeta.put(entry.getKey(), entry.getValue());
        }
        if (imageMeta != null) for (String id : disabled) {
            if (WorkBuddyImages.isKnownImageModel(id) && WorkBuddyImages.allowedForProvider(providerId, id)) {
                imageMeta.put(id, new JSONObject().put("disabled", true).put("media_type", "image"));
            }
        }
    }
    /** RFC3339 or epoch seconds/milliseconds, as Qoder's pinned when(). */
    static String reset(Object raw) {
        Long t=raw instanceof String?RaccoonAccountService.billTime((String)raw):null;
        if(t==null) try {
            if(!(raw instanceof Number)&&!(raw instanceof String))return null;
            String s=raw.toString().trim();if(s.isEmpty())return null;
            double n=Double.parseDouble(s);if(!Double.isFinite(n)||n<=0)return null;
            n=n<1e12?n*1000:n;if(n>8640000000000000L)return null;t=(long)n;
        } catch(Exception ignored){return null;}
        java.text.SimpleDateFormat f=new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));return f.format(new Date(t));
    }
}
