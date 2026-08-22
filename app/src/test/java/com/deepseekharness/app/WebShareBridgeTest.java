package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WebShareBridgeTest {

    @Test
    public void exposesOnlyQuotedMetadataAndAHandledBit() {
        String script = WebShareBridge.dispatchScript("card'\".png", "image/png");

        assertTrue(script.contains("new CustomEvent('" + WebShareBridge.EVENT_NAME + "'"));
        assertTrue(script.contains("cancelable: true"));
        assertTrue(script.contains("event.defaultPrevented"));
        assertFalse(script.contains("content://"));
        assertFalse(script.contains("card'\".png"));
        assertTrue(WebShareBridge.wasHandled("true"));
        assertFalse(WebShareBridge.wasHandled("false"));
    }
}
