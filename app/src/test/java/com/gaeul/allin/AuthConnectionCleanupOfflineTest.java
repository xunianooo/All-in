package com.gaeul.allin;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;

/** URL connections are entirely synthetic. The test does not open network sockets. */
public final class AuthConnectionCleanupOfflineTest {
    private static Connection expected;

    private static final class Connection extends HttpURLConnection {
        final String text;
        final boolean writeFails, readFails;
        int disconnected;
        boolean bodyClosed;

        Connection(URL url, String text, boolean writeFails, boolean readFails) {
            super(url);
            this.text = text;
            this.writeFails = writeFails;
            this.readFails = readFails;
        }

        @Override public int getResponseCode() { return 200; }
        @Override public void connect() { }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() { disconnected++; }
        @Override public OutputStream getOutputStream() throws IOException {
            if (writeFails) throw new IOException("fixture write failure");
            return new ByteArrayOutputStream();
        }

        @Override public InputStream getInputStream() {
            ByteArrayInputStream bytes = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
            return new InputStream() {
                @Override public int read() throws IOException {
                    if (readFails) throw new IOException("fixture read failure");
                    return bytes.read();
                }
                @Override public void close() { bodyClosed = true; }
            };
        }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static Connection setup(String text, boolean writeFails, boolean readFails) throws Exception {
        expected = new Connection(new URL("https://fixture.invalid/"), text, writeFails, readFails);
        return expected;
    }

    private static Method privateMethod(Class<?> owner, String name, Class<?>... parameters) throws Exception {
        Method method = owner.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }

    private static void expectIo(Method method, Object... args) throws Exception {
        try {
            method.invoke(null, args);
            throw new AssertionError("fixture I/O exception disappeared");
        } catch (InvocationTargetException failure) {
            check(failure.getCause() instanceof IOException, "original IOException retained");
        }
    }

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                if (expected == null) throw new AssertionError("unexpected second connection");
                Connection result = expected;
                expected = null;
                return result;
            }
            @Override protected URLConnection openConnection(URL url, Proxy proxy) { return openConnection(url); }
        });

        Connection exchange = setup("{\"token\":\"fixture\",\"expires_at\":4102444800}", false, false);
        check(CopilotAuth.exchangeResult("fixture").token != null
                && exchange.disconnected == 1 && exchange.bodyClosed, "Copilot success closes body and connection");

        Connection poll = setup("{\"error\":\"authorization_pending\"}", false, false);
        check("pending".equals(ClineAuth.pollDeviceFlow("fixture").status)
                && poll.disconnected == 1 && poll.bodyClosed, "Cline pending closes body and connection");

        Method get = privateMethod(QoderAuth.class, "httpGet", String.class, String.class);
        Connection readError = setup("", false, true);
        expectIo(get, "https://fixture.invalid/", null);
        check(readError.disconnected == 1 && readError.bodyClosed, "Qoder read failure closes body and connection");

        Method post = privateMethod(MiniMaxAuth.class, "postForm", String.class, String.class,
                int[].class, String[].class, boolean.class);
        Connection writeError = setup("", true, false);
        expectIo(post, "https://fixture.invalid/", "fixture", null, null, true);
        check(writeError.disconnected == 1, "MiniMax write failure closes connection");

        System.out.println("AuthConnectionCleanupOfflineTest passed");
    }
}
