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

/** Loopback-only HTTP fixture used by the x86_64 UI verification flavor. */
final class MockHarnessServer {

    private ServerSocket server;
    private Thread thread;

    synchronized void start(int port) throws IOException {
        if (server != null && !server.isClosed()) return;
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
        server = socket;
        thread = new Thread(() -> serve(socket), "dsha-mock-http");
        thread.setDaemon(true);
        thread.start();
    }

    private void serve(ServerSocket listeningSocket) {
        while (!listeningSocket.isClosed()) {
            try (Socket client = listeningSocket.accept()) {
                client.setSoTimeout(2000);
                BufferedReader request = new BufferedReader(new InputStreamReader(
                        client.getInputStream(), StandardCharsets.US_ASCII));
                while (true) {
                    String line = request.readLine();
                    if (line == null || line.isEmpty()) break;
                }
                writeResponse(client.getOutputStream());
            } catch (IOException e) {
                if (!listeningSocket.isClosed()) android.util.Log.w("DSHA", "Mock HTTP request failed", e);
            }
        }
    }

    private void writeResponse(OutputStream output) throws IOException {
        String html = "<!doctype html><html lang='zh-CN'><meta charset='utf-8'>" +
                "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
                "<style>body{margin:0;background:#0d1117;color:#e6edf3;font:16px system-ui}" +
                ".shell{max-width:720px;margin:auto;padding:32px 22px}.badge{display:inline-block;padding:5px 10px;" +
                "border:1px solid #2f81f7;border-radius:999px;color:#79c0ff}.card{margin-top:22px;padding:20px;" +
                "background:#161b22;border:1px solid #30363d;border-radius:16px}code{color:#a5d6ff}</style>" +
                "<body><main class='shell' data-dsha-agent-rp-ready><span class='badge'>Mock runtime · loopback only</span>" +
                "<h1>Agent RP Android</h1><p>原生壳、WebView 导航与 Android 前台服务已经连通。</p>" +
                "<section class='card'><b>固定运行时</b><p>DSH <code>" +
                RuntimeManifest.DSH_VERSION + "</code></p>" +
                "<p>Agent RP <code>" + RuntimeManifest.AGENT_RP_COMMIT.substring(0, 7) + "</code></p>" +
                "<p>Native Host <code>" + NativeHostManifest.PROTOCOL_ID + " v" +
                NativeHostManifest.PROTOCOL_VERSION + "</code></p>" +
                "<p>真实 PRoot 仅在 arm64 真机 flavor 中启用。</p></section></main></body></html>";
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    synchronized boolean isRunning() {
        return server != null && !server.isClosed() && thread != null && thread.isAlive();
    }

    synchronized void stop() {
        ServerSocket socket = server;
        server = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closing an already closed fixture socket needs no recovery.
            }
        }
        thread = null;
    }
}
