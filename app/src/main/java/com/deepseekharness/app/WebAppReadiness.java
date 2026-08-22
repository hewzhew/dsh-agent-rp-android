package com.deepseekharness.app;

/** Content-free browser readiness probe for the DSH shell and Agent RP client. */
final class WebAppReadiness {

    enum Phase {
        LOADING,
        WEB_READY,
        AGENT_RP_READY
    }

    private static final String PROBE_SCRIPT = """
            (() => {
              if (document.querySelector(
                '[data-agent-rp-action="open-workbench"], '
                + '[data-agent-rp-status], [data-dsha-agent-rp-ready]'
              )) return 'agent-rp-ready';
              if (document.readyState === 'interactive' || document.readyState === 'complete') {
                return 'web-ready';
              }
              return 'loading';
            })()
            """;

    private WebAppReadiness() {
    }

    static String probeScript() {
        return PROBE_SCRIPT;
    }

    /** WebView returns JavaScript strings as JSON string literals. */
    static Phase parse(String javascriptResult) {
        if ("\"agent-rp-ready\"".equals(javascriptResult)) return Phase.AGENT_RP_READY;
        if ("\"web-ready\"".equals(javascriptResult)) return Phase.WEB_READY;
        return Phase.LOADING;
    }

    static String describe(Phase phase) {
        if (phase == Phase.AGENT_RP_READY) return "Agent RP 已加载";
        if (phase == Phase.WEB_READY) return "Web UI 已响应，正在装载 Agent RP…";
        return "正在装载 Web UI…";
    }
}
