package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Verifies the native-to-web back contract without an Android device. */
public class WebBackBridgeTest {

    @Test
    public void dispatchesCancelableNativeBackBeforeEscapeFallback() {
        String script = WebBackBridge.dispatchScript();

        assertTrue(script.contains("new CustomEvent('" + WebBackBridge.EVENT_NAME + "'"));
        assertTrue(script.contains("cancelable: true"));
        assertTrue(script.indexOf("window.dispatchEvent(nativeBack)")
                < script.indexOf("new KeyboardEvent('keydown'"));
        assertTrue(script.contains("[data-sidebar-drawer]"));
        assertTrue(script.contains("[role=\"dialog\"][aria-modal]"));
    }

    @Test
    public void acceptsOnlyAnExplicitHandledResult() {
        assertTrue(WebBackBridge.wasHandled("true"));
        assertTrue(WebBackBridge.wasHandled("  true \n"));
        assertFalse(WebBackBridge.wasHandled("false"));
        assertFalse(WebBackBridge.wasHandled("null"));
        assertFalse(WebBackBridge.wasHandled(null));
    }
}
