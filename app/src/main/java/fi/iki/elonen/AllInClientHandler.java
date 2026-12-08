package fi.iki.elonen;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Custom {@link NanoHTTPD.ClientHandler} that reads already-validated headers straight from
 * {@link AllInRawHeaderInputStream} up to 64 KiB, completely bypassing NanoHTTPD 2.3.1's fixed
 * 8 KiB {@code HTTPSession.BUFSIZE} cap while preserving HTTP/1.1 keep-alive, chunked bodies,
 * lazy {@code 100-continue}, and {@code BoundedAsyncRunner} tracking.
 */
public final class AllInClientHandler extends NanoHTTPD.ClientHandler {
    private final NanoHTTPD server;
    private final Socket acceptSocket;
    private final InputStream rawInput;
    private final long headerDeadlineMillis;
    private final long bodyDeadlineMillis;
    private volatile AllInRawHeaderInputStream activeGuarded;

    public AllInClientHandler(NanoHTTPD server, Socket acceptSocket, InputStream rawInput) {
        this(server, acceptSocket, rawInput,
                AllInRawHeaderInputStream.HEADER_DEADLINE_MILLIS,
                AllInRawHeaderInputStream.BODY_DEADLINE_MILLIS);
    }

    AllInClientHandler(NanoHTTPD server, Socket acceptSocket, InputStream rawInput,
                       long headerDeadlineMillis, long bodyDeadlineMillis) {
        server.super(rawInput, acceptSocket);
        this.server = server;
        this.acceptSocket = acceptSocket;
        this.rawInput = rawInput;
        this.headerDeadlineMillis = headerDeadlineMillis;
        this.bodyDeadlineMillis = bodyDeadlineMillis;
    }

    @Override
    public void close() {
        AllInRawHeaderInputStream g = activeGuarded;
        if (g != null) {
            try { g.close(); } catch (IOException ignored) { }
        }
        super.close();
    }

    @Override
    public void run() {
        OutputStream outputStream = null;
        AllInRawHeaderInputStream guarded = null;
        try {
            outputStream = acceptSocket.getOutputStream();
            guarded = new AllInRawHeaderInputStream(rawInput, outputStream, headerDeadlineMillis, bodyDeadlineMillis);
            activeGuarded = guarded;
            InetAddress inetAddress = acceptSocket.getInetAddress();
            String remoteIp = inetAddress == null ? ""
                    : (inetAddress.isLoopbackAddress() || inetAddress.isAnyLocalAddress()
                    ? "127.0.0.1" : inetAddress.getHostAddress());
            String remoteHostname = remoteIp;

            while (!acceptSocket.isClosed()) {
                AllInRawHeaderInputStream.ParsedHeader parsed;
                try {
                    parsed = guarded.readParsedHeader();
                } catch (SocketTimeoutException | SocketException e) {
                    break;
                } catch (IOException e) {
                    break;
                }
                if (parsed == null) break;

                NanoHTTPD.Method method = NanoHTTPD.Method.lookup(parsed.method);
                if (method == null) {
                    NanoHTTPD.Response bad = NanoHTTPD.newFixedLengthResponse(
                            NanoHTTPD.Response.Status.BAD_REQUEST, NanoHTTPD.MIME_PLAINTEXT,
                            "BAD REQUEST: Syntax error. HTTP verb " + parsed.method + " unhandled.");
                    bad.closeConnection(true);
                    bad.setKeepAlive(false);
                    bad.send(outputStream);
                    bad.close();
                    break;
                }

                String target = parsed.target;
                String queryString = null;
                String uri;
                Map<String, List<String>> parameters;
                try {
                    int qmi = target.indexOf('?');
                    if (qmi >= 0) {
                        queryString = target.substring(qmi + 1);
                        uri = NanoHTTPD.decodePercent(target.substring(0, qmi));
                    } else {
                        uri = NanoHTTPD.decodePercent(target);
                    }
                    parameters = queryString == null
                            ? new HashMap<String, List<String>>()
                            : NanoHTTPD.decodeParameters(queryString);
                } catch (IllegalArgumentException badEncoding) {
                    NanoHTTPD.Response bad = NanoHTTPD.newFixedLengthResponse(
                            NanoHTTPD.Response.Status.BAD_REQUEST, NanoHTTPD.MIME_PLAINTEXT, "BAD REQUEST: Invalid URL encoding.");
                    bad.closeConnection(true);
                    bad.setKeepAlive(false);
                    bad.send(outputStream);
                    bad.close();
                    break;
                }

                Map<String, String> headers = parsed.headers;
                if (!remoteIp.isEmpty()) {
                    headers.put("remote-addr", remoteIp);
                    headers.put("http-client-ip", remoteIp);
                }

                Session session = new Session(server, method, uri, queryString, headers, parameters,
                        guarded.currentBodyView(), remoteIp, remoteHostname);
                NanoHTTPD.Response response = null;
                boolean keepAlive = false;
                boolean sendStarted = false;
                try {
                    response = server.serve(session);
                    if (response == null) {
                        response = NanoHTTPD.newFixedLengthResponse(
                                NanoHTTPD.Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT,
                                "SERVER INTERNAL ERROR: Serve() returned a null response.");
                        response.closeConnection(true);
                    }
                    String connHeader = headers.get("connection");
                    boolean clientKeepAlive = "HTTP/1.1".equals(parsed.protocolVersion)
                            && (connHeader == null || !connHeader.toLowerCase(Locale.ROOT).contains("close"));
                    if (guarded.mustCloseConnection()) {
                        response.closeConnection(true);
                    }
                    keepAlive = clientKeepAlive && !response.isCloseConnection();
                    response.setRequestMethod(method);
                    response.setKeepAlive(keepAlive);
                    String acceptEncoding = headers.get("accept-encoding");
                    boolean useGzip = acceptEncoding != null && acceptEncoding.contains("gzip")
                            && server.useGzipWhenAccepted(response);
                    response.setGzipEncoding(useGzip);
                    sendStarted = true;
                    response.send(outputStream);
                } catch (Throwable err) {
                    keepAlive = false;
                    if (sendStarted || err instanceof SocketException || err instanceof SocketTimeoutException) {
                        break;
                    }
                    try {
                        NanoHTTPD.Response fail = NanoHTTPD.newFixedLengthResponse(
                                NanoHTTPD.Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_PLAINTEXT,
                                "SERVER INTERNAL ERROR");
                        fail.closeConnection(true);
                        fail.setKeepAlive(false);
                        fail.send(outputStream);
                        fail.close();
                    } catch (Throwable ignored) { }
                } finally {
                    if (response != null) {
                        try { response.close(); } catch (IOException ignored) { }
                    }
                }
                if (!keepAlive) {
                    if (sendStarted && guarded.hasUnreadBody() && !guarded.isPendingContinue() && !acceptSocket.isClosed()) {
                        lingerClose(acceptSocket, rawInput, outputStream);
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (guarded != null) {
                try { guarded.close(); } catch (IOException ignored) { }
            }
            if (outputStream != null) {
                try { outputStream.close(); } catch (IOException ignored) { }
            }
            try { rawInput.close(); } catch (IOException ignored) { }
            try { acceptSocket.close(); } catch (IOException ignored) { }
            server.asyncRunner.closed(this);
        }
    }

    /** RFC 9112 §9.6: bounded half-close + drain on early error rejection so the client reads 413/503 instead of RST. */
    private static void lingerClose(Socket socket, InputStream rawInput, OutputStream outputStream) {
        try { outputStream.flush(); } catch (IOException ignored) { }
        try { socket.shutdownOutput(); } catch (IOException | UnsupportedOperationException ignored) { }
        try {
            socket.setSoTimeout(50);
            long deadline = System.nanoTime() + 100_000_000L;
            int remaining = 1024 * 1024;
            byte[] discard = new byte[8192];
            while (remaining > 0 && System.nanoTime() - deadline < 0L) {
                int n = rawInput.read(discard, 0, Math.min(discard.length, remaining));
                if (n < 0) break;
                remaining -= n;
            }
        } catch (IOException ignored) { }
    }

    private static final class Session implements NanoHTTPD.IHTTPSession {
        private final NanoHTTPD server;
        private final NanoHTTPD.Method method;
        private final String uri;
        private final String queryParameterString;
        private final Map<String, String> headers;
        private final Map<String, List<String>> parameters;
        private final InputStream inputStream;
        private final String remoteIp;
        private final String remoteHostname;
        private NanoHTTPD.CookieHandler cookies;

        Session(NanoHTTPD server, NanoHTTPD.Method method, String uri, String queryParameterString,
                Map<String, String> headers, Map<String, List<String>> parameters,
                InputStream inputStream, String remoteIp, String remoteHostname) {
            this.server = server;
            this.method = method;
            this.uri = uri;
            this.queryParameterString = queryParameterString;
            this.headers = headers;
            this.parameters = parameters;
            this.inputStream = inputStream;
            this.remoteIp = remoteIp;
            this.remoteHostname = remoteHostname;
        }

        @Override public void execute() throws IOException { }

        @Override public NanoHTTPD.CookieHandler getCookies() {
            if (cookies == null) cookies = server.new CookieHandler(headers);
            return cookies;
        }

        @Override public Map<String, String> getHeaders() { return headers; }
        @Override public InputStream getInputStream() { return inputStream; }
        @Override public NanoHTTPD.Method getMethod() { return method; }

        @Override @Deprecated public Map<String, String> getParms() {
            Map<String, String> single = new HashMap<>();
            for (Map.Entry<String, List<String>> e : parameters.entrySet()) {
                List<String> list = e.getValue();
                if (list != null && !list.isEmpty()) single.put(e.getKey(), list.get(0));
            }
            return single;
        }

        @Override public Map<String, List<String>> getParameters() { return parameters; }
        @Override public String getQueryParameterString() { return queryParameterString; }
        @Override public String getUri() { return uri; }

        @Override public void parseBody(Map<String, String> files) throws IOException, NanoHTTPD.ResponseException {
            // GatewayServer uses IngressBody for bounded UTF-8/chunked/gzip/zstd body reading.
        }

        @Override public String getRemoteIpAddress() { return remoteIp; }
        @Override public String getRemoteHostName() { return remoteHostname; }
    }
}
