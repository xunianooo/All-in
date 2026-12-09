package com.gaeul.allin;

import fi.iki.elonen.NanoHTTPD;
import com.gaeul.allin.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class GatewayAddressOfflineTest {
    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static JSONObject info(int port, String ip, String bind) throws Exception {
        return GatewayServer.gatewayAddressInfo(port, ip, bind);
    }
    static final class Fixture extends NanoHTTPD {
        final GatewayServer gateway;
        Fixture(boolean heartbeat) throws Exception {
            super("127.0.0.1", 0);
            JSONObject config = new JSONObject()
                    .put("providers", new com.gaeul.allin.json.JSONArray())
                    .put("server", new JSONObject().put("authKey", "fixture-key"))
                    .put("setup", new JSONObject().put("done", true))
                    .put("resilience", new JSONObject().put("heartbeat", heartbeat));
            gateway = RoutingSetupOfflineTest.server(config);
        }
        void attach() throws Exception {
            Field socket = NanoHTTPD.class.getDeclaredField("myServerSocket");
            socket.setAccessible(true);
            socket.set(gateway, socket.get(this));
        }
        @Override public Response serve(IHTTPSession session) { return gateway.serve(session); }
    }
    static GatewayLanAddress.Candidate network(boolean wifi, boolean ethernet, boolean vpn, boolean active, String... ips)
            throws Exception {
        List<InetAddress> addresses = new ArrayList<>();
        for (String ip : ips) addresses.add(InetAddress.getByName(ip));
        return new GatewayLanAddress.Candidate(wifi, ethernet, vpn, active, addresses);
    }

    static void testAddressSelection() throws Exception {
        GatewayLanAddress.Candidate mobile = network(false, false, false, true, "10.1.2.3", "100.64.1.1");
        GatewayLanAddress.Candidate vpn = network(true, false, true, true, "192.168.10.1");
        GatewayLanAddress.Candidate wifi = network(true, false, false, false, "fe80::15", "10.2.3.4");
        GatewayLanAddress.Candidate activeWifi = network(true, false, false, true, "100.64.0.10");
        GatewayLanAddress.Candidate ethernet = network(false, true, false, true, "192.168.9.1");
        check("10.2.3.4".equals(GatewayLanAddress.select(Arrays.asList(mobile, vpn, wifi, ethernet))),
                "Wi-Fi beats private cellular, VPN claiming Wi-Fi and active Ethernet");
        check("100.64.0.10".equals(GatewayLanAddress.select(Arrays.asList(mobile, vpn, wifi, activeWifi))),
                "prefer current Wi-Fi across multiple Wi-Fi links, including shared IPv4");
        check(GatewayLanAddress.select(Arrays.asList(mobile, vpn)).isEmpty(), "no mobile or VPN address");
        check("192.168.9.1".equals(GatewayLanAddress.select(Arrays.asList(mobile, vpn, ethernet))), "Ethernet is usable");
        check(GatewayLanAddress.select(Arrays.asList(network(true, false, false, true, "169.254.1.1", "127.0.0.1", "198.18.0.1"))).isEmpty(),
                "link-local, loopback and fake IP ranges are not advertised");
    }

    static String httpLine(InputStream socket) throws Exception {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int next; (next = socket.read()) != '\n'; ) {
            if (next < 0) throw new EOFException("unexpected end of HTTP response");
            if (next != '\r') line.write(next);
        }
        return new String(line.toByteArray(), StandardCharsets.US_ASCII);
    }

    static void testEarlyReplyClosesSocket(boolean heartbeat) throws Exception {
        Fixture fixture = new Fixture(heartbeat);
        try {
            fixture.start(2000, true);
            fixture.attach();
            int port = fixture.getListeningPort();
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(2000);
                String post = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + port
                        + "\r\nAuthorization: Bearer fixture-wrong\r\nContent-Type: application/json"
                        + "\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\n{}";
                socket.getOutputStream().write(post.getBytes(StandardCharsets.US_ASCII));
                InputStream in = socket.getInputStream();
                check(httpLine(in).startsWith("HTTP/1.1 401"), "wrong-key POST returns 401");
                int length = -1;
                boolean closes = false;
                for (String line; !(line = httpLine(in)).isEmpty(); ) {
                    String header = line.toLowerCase(Locale.ROOT);
                    if (header.equals("connection: close")) closes = true;
                    if (header.startsWith("content-length:")) length = Integer.parseInt(header.substring(15).trim());
                }
                check(closes && length >= 0, "pre-body rejection must announce connection close");
                check(in.readNBytes(length).length == length && in.read() == -1, "listener closes the rejected socket");
            }
            HttpURLConnection good = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/v1/models").openConnection();
            good.setRequestProperty("Authorization", "Bearer fixture-key");
            good.setReadTimeout(2000);
            try {
                check(good.getResponseCode() == 200, "correct authentication succeeds on the next connection");
                try (InputStream body = good.getInputStream()) { body.readAllBytes(); }
            } finally { good.disconnect(); }
        } finally { fixture.stop(); }
    }

    public static void main(String[] args) throws Exception {
        testAddressSelection();
        testEarlyReplyClosesSocket(false);
        testEarlyReplyClosesSocket(true);
        JSONObject address = info(12345, "192.168.1.22", null);
        check(address.getString("localBaseUrl").equals("http://127.0.0.1:12345/v1"), "actual port in local URL");
        check(address.getString("lanBaseUrl").equals("http://192.168.1.22:12345/v1"), "valid LAN IPv4");
        check(address.getString("listenAddress").equals("0.0.0.0"), "wildcard hostname");
        for (String invalid : new String[]{"", "0.0.0.0", "127.1.2.3", "169.254.1.1", "224.1.2.3", "255.255.255.255", "256.1.2.3", "192.168.01.2", "::1", "example.com"})
            check(info(12345, invalid, null).getString("lanBaseUrl").isEmpty(), "invalid IP: " + invalid);
        check(info(12345, "100.64.1.2", null).getString("lanBaseUrl").equals("http://100.64.1.2:12345/v1"),
                "a shared IPv4 chosen on Wi-Fi is included in the LAN URL");
        check(info(12345, "8.8.8.8", null).getString("lanBaseUrl").isEmpty(), "public address is not a LAN endpoint");
        check(info(12345, "192.168.1.22", "192.168.1.22").getString("localBaseUrl").isEmpty(), "specific LAN bind does not advertise loopback");
        check(info(12345, "192.168.1.22", "127.0.0.1").getString("lanBaseUrl").isEmpty(), "loopback bind does not advertise LAN");
        for (int port : new int[]{-1, 0, 65536}) {
            JSONObject unavailable = info(port, "192.168.1.22", null);
            check(unavailable.getString("localBaseUrl").isEmpty() && unavailable.getString("lanBaseUrl").isEmpty(), "invalid port: " + port);
        }
        Fixture fixture = new Fixture(false);
        try {
            fixture.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
            fixture.attach();
            int port = fixture.getListeningPort();
            HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/eta/import").openConnection();
            conn.setRequestProperty("X-All-In-Management", GatewayManagementCredential.get());
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            check(conn.getResponseCode() == 200, "ETA import response");
            StringBuilder body = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line; while ((line = in.readLine()) != null) body.append(line);
            }
            JSONObject result = new JSONObject(body.toString());
            String expected = "http://127.0.0.1:" + port + "/v1";
            check(result.getString("baseUrl").equals(expected), "ETA import uses real listening port");
            check(result.getString("snippet").contains("Base URL: " + expected), "snippet agrees with baseUrl");
            conn.disconnect();
        } finally { fixture.stop(); }
        System.out.println("GatewayAddressOfflineTest OK");
    }
}
