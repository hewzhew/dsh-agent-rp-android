package com.deepseekharness.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Verifies native-host discovery without an Android device or WebView. */
public class NativeHostServerTest {

    @Test
    public void manifestSeparatesHostFromProductPlugins() throws Exception {
        NativeHostManifest manifest = manifest();
        JSONObject json = new JSONObject(manifest.toJson());

        assertEquals("dsh.native-host", json.getString("protocol"));
        assertEquals(1, json.getInt("version"));
        assertEquals("android", json.getJSONObject("host").getString("platform"));
        assertEquals("0.1.0-rc.7", json.getJSONObject("host").getString("dshVersion"));
        JSONArray capabilities = json.getJSONArray("capabilities");
        assertEquals(1, capabilities.length());
        assertEquals("host.info", capabilities.getJSONObject(0).getString("id"));
        assertFalse(manifest.toJson().contains("agent-rp"));
        assertFalse(manifest.toJson().contains("tavern"));
    }

    @Test
    public void serverPublishesOnlyTheReadOnlyLoopbackManifest() throws Exception {
        AtomicInteger diagnosticRefreshes = new AtomicInteger();
        NativeHostServer server = new NativeHostServer(
                manifest(), diagnosticRefreshes::incrementAndGet);
        server.start();
        try {
            URI endpoint = URI.create(server.endpoint());
            assertEquals("127.0.0.1", endpoint.getHost());
            assertTrue(endpoint.getPort() > 0);
            assertTrue(server.isRunning());
            assertEquals(0, server.manifestReadCount());

            Response manifestResponse = request(server.endpoint() + "/capabilities", "GET");
            assertEquals(200, manifestResponse.status);
            assertEquals("dsh.native-host",
                    new JSONObject(manifestResponse.body).getString("protocol"));
            assertNull(manifestResponse.allowOrigin);
            assertEquals(1, server.manifestReadCount());
            assertEquals(1, diagnosticRefreshes.get());

            assertEquals(404, request(server.endpoint() + "/missing", "GET").status);
            assertEquals(405, request(server.endpoint() + "/capabilities", "POST").status);
            assertEquals(1, server.manifestReadCount());
            assertEquals(1, diagnosticRefreshes.get());
        } finally {
            server.stop();
        }
        assertFalse(server.isRunning());
    }

    private static NativeHostManifest manifest() {
        return new NativeHostManifest(
                "com.dsh.agentrp.preview.mock", "0.1.0-spike.1-mock", "mock", "0.1.0-rc.7");
    }

    private static Response request(String url, String method) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(2000);
        connection.setRequestMethod(method);
        int status = connection.getResponseCode();
        InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        StringBuilder body = new StringBuilder();
        if (stream != null) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
            }
        }
        String allowOrigin = connection.getHeaderField("Access-Control-Allow-Origin");
        connection.disconnect();
        return new Response(status, body.toString(), allowOrigin);
    }

    private static final class Response {
        final int status;
        final String body;
        final String allowOrigin;

        Response(int status, String body, String allowOrigin) {
            this.status = status;
            this.body = body;
            this.allowOrigin = allowOrigin;
        }
    }
}
