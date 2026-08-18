package com.deepseekharness.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/** Loopback transport for the versioned native-host capability manifest. */
final class NativeHostServer {

    private static final int MAX_REQUEST_LINE = 4096;
    private static final int MAX_HEADER_CHARS = 32768;
    private static final String MANIFEST_PATH = "/v1/capabilities";

    private final NativeHostManifest manifest;
    private final Runnable manifestReadListener;
    private final AtomicLong manifestReads = new AtomicLong();
    private ServerSocket server;
    private Thread thread;

    /**
     * Creates a server for one immutable host manifest.
     *
     * @param manifest discovery information returned to DSH
     */
    NativeHostServer(NativeHostManifest manifest) {
        this(manifest, () -> { });
    }

    /**
     * Creates a server with a diagnostic callback after each complete manifest response.
     *
     * @param manifest discovery information returned to DSH
     * @param manifestReadListener callback that refreshes host diagnostics
     */
    NativeHostServer(NativeHostManifest manifest, Runnable manifestReadListener) {
        this.manifest = Objects.requireNonNull(manifest, "manifest");
        this.manifestReadListener = Objects.requireNonNull(
                manifestReadListener, "manifestReadListener");
    }

    /** Starts the server on an ephemeral loopback port. */
    synchronized void start() throws IOException {
        if (server != null && !server.isClosed()) return;
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        server = socket;
        thread = new Thread(() -> serve(socket), "dsh-native-host");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Returns the versioned base endpoint passed to the DSH process.
     *
     * @return loopback endpoint ending in {@code /v1}
     */
    synchronized String endpoint() {
        if (server == null || server.isClosed()) {
            throw new IllegalStateException("Native host server is not running");
        }
        return "http://127.0.0.1:" + server.getLocalPort() + "/v1";
    }

    /** @return whether the loopback listener is active */
    synchronized boolean isRunning() {
        return server != null && !server.isClosed() && thread != null && thread.isAlive();
    }

    /** @return number of complete manifest responses served during this listener lifetime */
    long manifestReadCount() {
        return manifestReads.get();
    }

    /** Stops the listener and invalidates its ephemeral endpoint. */
    synchronized void stop() {
        ServerSocket socket = server;
        server = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closing an already closed listener needs no recovery.
            }
        }
        thread = null;
    }

    private void serve(ServerSocket listeningSocket) {
        while (!listeningSocket.isClosed()) {
            try (Socket client = listeningSocket.accept()) {
                handle(client);
            } catch (IOException ignored) {
                // A malformed client or listener shutdown must not terminate the Android host.
            }
        }
    }

    private void handle(Socket client) throws IOException {
        client.setSoTimeout(2000);
        BufferedReader input = new BufferedReader(new InputStreamReader(
                client.getInputStream(), StandardCharsets.US_ASCII));
        String requestLine = input.readLine();
        if (requestLine == null) return;
        if (requestLine.length() > MAX_REQUEST_LINE || !readHeaders(input, requestLine.length())) {
            writeResponse(client.getOutputStream(), 400, "Bad Request", errorJson("bad_request"), null);
            return;
        }
        String[] parts = requestLine.split(" ", 3);
        if (parts.length != 3) {
            writeResponse(client.getOutputStream(), 400, "Bad Request", errorJson("bad_request"), null);
            return;
        }
        if (!"GET".equals(parts[0])) {
            writeResponse(client.getOutputStream(), 405, "Method Not Allowed",
                    errorJson("method_not_allowed"), "Allow: GET\r\n");
            return;
        }
        if (!MANIFEST_PATH.equals(parts[1])) {
            writeResponse(client.getOutputStream(), 404, "Not Found", errorJson("not_found"), null);
            return;
        }
        writeResponse(client.getOutputStream(), 200, "OK", manifest.toJson(), null);
        manifestReads.incrementAndGet();
        try {
            manifestReadListener.run();
        } catch (RuntimeException ignored) {
            // Diagnostics cannot invalidate a response that was already sent successfully.
        }
    }

    private boolean readHeaders(BufferedReader input, int consumed) throws IOException {
        int total = consumed;
        while (true) {
            String line = input.readLine();
            if (line == null || line.isEmpty()) return true;
            total += line.length();
            if (total > MAX_HEADER_CHARS) return false;
        }
    }

    private static String errorJson(String code) {
        return "{\"error\":\"" + code + "\"}";
    }

    private static void writeResponse(OutputStream output, int status, String reason, String json,
                                      String extraHeaders) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + (extraHeaders == null ? "" : extraHeaders)
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }
}
