package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.LongConsumer;

/** Client-visible evidence of a received rate rejection, never a guess from a broken socket. */
final class CooldownFeedback {
    static final long DEFAULT_MS = 60000L, MAX_MS = 21600000L, MAX_RESET_MS = 24L * 60L * 60L * 1000L;
    private static final Pattern RESET = Pattern.compile(
            "(?:您的使用量已超出频率限制[，,]\\s*将在\\s*"
                    + "|usage exceeds frequency limit,\\s*but don['’]t worry,\\s*your usage will reset at\\s+)"
                    + "(\\d{4})-(\\d{2})-(\\d{2})[ T](\\d{2}):(\\d{2}):(\\d{2})\\s*"
                    + "(?:UTC|GMT)([+-])(\\d{1,2})(?::?(\\d{2}))?(?![\\w:+-])",
            Pattern.CASE_INSENSITIVE);
    private CooldownFeedback() { }
    private static boolean startsWithJsonObject(String body) {
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c > ' ') return c == '{';
        }
        return false;
    }

    static boolean limited(int status, String body) {
        if (body == null || body.isEmpty()) return status == 429;
        if (status != 429) {
            if (!startsWithJsonObject(body)) return false;
            if (body.indexOf("\\u00") < 0 && (body.indexOf("error") < 0 || body.indexOf("rate_limit") < 0)) return false;
        }
        try {
            JSONObject root = new JSONObject(body), error = root.optJSONObject("error");
            if (error == null) return status == 429;
            String code = error.optString("code", error.optString("type", ""));
            if(java.util.Arrays.asList("insufficient_quota","quota_exceeded","credits_exhausted","authentication_error","permission_error").contains(code))return false;
            return status == 429 || java.util.Arrays.asList("user_model_rate_limited", "rate_limit", "rate_limit_error", "rate_limit_exceeded", "requests_rate_limited").contains(code);
        } catch (Exception invalid) { return status == 429; }
    }
    static long waitMillis(String header, long remaining, long now) {
        String safe = ProviderRetryPolicy.safeRetryAfter(header, now);
        long upstream = safe == null ? (remaining > 0 ? remaining : DEFAULT_MS) : Long.parseLong(safe) * 1000L;
        return Math.min(MAX_MS, Math.max(Math.max(0, remaining), upstream));
    }
    /** An explicit reset timestamp in the upstream error body beats the generic 60s fallback. */
    static long upstreamResetAt(String errorBody, long now) {
        if (errorBody == null || errorBody.isEmpty() || errorBody.length() > 65536) return 0;
        Matcher match = RESET.matcher(errorBody);
        if (!match.find()) return 0;
        try {
            int hours = Integer.parseInt(match.group(8));
            int minutes = match.group(9) == null ? 0 : Integer.parseInt(match.group(9));
            if (minutes > 59 || hours > 14 || (hours == 14 && minutes != 0)) return 0;
            int sign = "-".equals(match.group(7)) ? -1 : 1;
            Calendar calendar = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
            calendar.clear();
            calendar.setLenient(false);
            calendar.set(number(match, 1), number(match, 2) - 1, number(match, 3),
                    number(match, 4), number(match, 5), number(match, 6));
            long reset = calendar.getTimeInMillis() - sign * (hours * 60L + minutes) * 60000L;
            return reset > now && reset - now <= MAX_RESET_MS ? reset : 0;
        } catch (IllegalArgumentException invalid) { return 0; }
    }
    private static int number(Matcher match, int group) { return Integer.parseInt(match.group(group)); }
    static long waitMillis(String header, String errorBody, long remaining, long now) {
        long reset = upstreamResetAt(errorBody, now);
        if (reset > 0) return Math.max(Math.max(0, remaining), reset - now);
        return waitMillis(header, remaining, now);
    }
    static JSONObject body(String provider, String original, String header, long remaining, long now) {
        String name = provider != null && provider.matches("[a-zA-Z0-9_-]{1,64}") ? provider : "upstream";
        long reset = upstreamResetAt(original, now);
        long wait = waitMillis(header, original, remaining, now), seconds = (wait + 999) / 1000;
        String code = "rate_limit_error";
        try {
            JSONObject e = new JSONObject(original).optJSONObject("error");
            if (e != null) {String originalCode=e.optString("code","");if("user_model_rate_limited".equals(originalCode)||originalCode.matches("[0-9]{1,9}"))code=originalCode;}
        } catch (Exception ignored) {
            if("trae-cn".equals(name)&&original!=null){java.util.regex.Matcher m=java.util.regex.Pattern.compile("code ([0-9]{1,9})").matcher(original);if(m.find())code=m.group(1);}
        }
        boolean said = reset > 0 || ProviderRetryPolicy.safeRetryAfter(header, now) != null;
        String message = name + " 已触发限流，" + (seconds > 0 ? "请在 " + seconds + " 秒后重试" : "可稍后重试")
                + (reset > 0 ? "（上游给出了恢复时刻，恢复时间以供应商为准）"
                        : said ? "（参考上游等待提示，恢复时间以供应商为准）" : "（网关保护性冷却时间，非上游恢复保证）");
        long until = now > Long.MAX_VALUE - wait ? Long.MAX_VALUE : now + wait;
        JSONObject detail = new JSONObject().put("type", "rate_limit_error").put("code", code).put("message", message)
                .put("provider", name).put("retry_after", seconds).put("retry_after_ms", wait)
                .put("cooldown_until", until).put("cooldown_source", reset > 0 ? "upstream_reset" : said ? "upstream_hint" : "gateway");
        return new JSONObject().put("type", "error").put("error", detail);
    }
    /** Rewrite explicit SSE rate errors before protocol projection; ordinary frames stay intact. */
    static final class Stream extends InputStream {
        private static final int MAX_FRAME = 8 * 1024 * 1024;
        private final BoundedSseReader source;
        private final String provider, retry;
        private final LongConsumer observe;
        private byte[] pending = new byte[0]; private int offset;
        private boolean ended;
        Stream(InputStream source, String provider, String retry, LongConsumer observe) {
            this.source = new BoundedSseReader(new InputStreamReader(source, StandardCharsets.UTF_8), MAX_FRAME, false);
            this.provider = provider; this.retry = retry; this.observe = observe;
        }
        private boolean fill() throws IOException {
            while (offset >= pending.length) {
                if (ended) return false;
                StringBuilder frame = new StringBuilder(), data = new StringBuilder(); String line;
                while ((line = source.readLine()) != null) {
                    if (frame.length() + line.length() + 1 > MAX_FRAME) throw new IOException("SSE frame exceeds limit");
                    frame.append(line).append('\n');
                    if (line.startsWith("data:")) { if (data.length()>0) data.append('\n'); data.append(line.substring(5).trim()); }
                    if (line.isEmpty()) break;
                }
                if (line == null) ended = true;
                if (frame.length() == 0) return false;
                String text = data.toString();
                if (data.length() > 0 && limited(0, text)) {
                    String hint = retry;
                    try {
                        JSONObject e = new JSONObject(text).optJSONObject("error");
                        Object seconds = e == null ? null : e.opt("retry_after");
                        if (seconds instanceof Number && ((Number)seconds).doubleValue() == ((Number)seconds).longValue() && ((Number)seconds).longValue() >= 0)
                            hint = String.valueOf(((Number)seconds).longValue());
                    } catch (Exception ignored) { }
                    long now = System.currentTimeMillis(), wait = waitMillis(hint, text, 0, now);
                    if (observe != null) observe.accept(wait);
                    JSONObject error = body(provider, text, hint, wait, now);
                    // This is a terminal error, not a normal finish or a synthetic successful [DONE].
                    frame = new StringBuilder("event: error\ndata: ").append(error).append("\n\n");
                    ended = true;
                }
                pending = frame.toString().getBytes(StandardCharsets.UTF_8); offset = 0;
            }
            return true;
        }
        @Override public int read() throws IOException { return fill() ? pending[offset++] & 255 : -1; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (off < 0 || len < 0 || len > b.length-off) throw new IndexOutOfBoundsException();
            if (len == 0) return 0; if (!fill()) return -1;
            int n = Math.min(len, pending.length-offset); System.arraycopy(pending,offset,b,off,n); offset += n; return n;
        }
        @Override public void close() throws IOException { ended = true; source.close(); }
    }
}
