package com.deepseekharness.app;

import org.json.JSONObject;

/** Content-free share hint dispatched after the Agent RP browser client is ready. */
final class WebShareBridge {

    static final String EVENT_NAME = "dsh:native-share";

    private WebShareBridge() {
    }

    static String dispatchScript(String name, String mediaType) {
        return "(() => { try { const event = new CustomEvent('" + EVENT_NAME
                + "', { cancelable: true, detail: { name: " + JSONObject.quote(name)
                + ", mediaType: " + JSONObject.quote(mediaType == null ? "" : mediaType)
                + " } }); window.dispatchEvent(event); return event.defaultPrevented; "
                + "} catch (_error) { return false; } })()";
    }

    static boolean wasHandled(String javascriptResult) {
        return javascriptResult != null && "true".equals(javascriptResult.trim());
    }
}
