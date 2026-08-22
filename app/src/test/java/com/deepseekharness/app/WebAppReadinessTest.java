package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Verifies that native fullscreen waits for the real Agent RP browser surface. */
public class WebAppReadinessTest {

    @Test
    public void probesStableContentFreeAgentRpMarkers() {
        String script = WebAppReadiness.probeScript();

        assertTrue(script.contains("data-agent-rp-action=\"open-workbench\""));
        assertTrue(script.contains("data-agent-rp-status"));
        assertTrue(script.contains("data-dsha-agent-rp-ready"));
        assertTrue(script.indexOf("agent-rp-ready") < script.indexOf("document.readyState"));
    }

    @Test
    public void distinguishesWebShellFromAgentRpReadiness() {
        assertEquals(WebAppReadiness.Phase.AGENT_RP_READY,
                WebAppReadiness.parse("\"agent-rp-ready\""));
        assertEquals(WebAppReadiness.Phase.WEB_READY,
                WebAppReadiness.parse("\"web-ready\""));
        assertEquals(WebAppReadiness.Phase.LOADING, WebAppReadiness.parse("null"));
        assertEquals("Web UI 已响应，正在装载 Agent RP…",
                WebAppReadiness.describe(WebAppReadiness.Phase.WEB_READY));
    }
}
