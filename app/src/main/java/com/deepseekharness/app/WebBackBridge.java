package com.deepseekharness.app;

/** One-way Android-back dispatch into the trusted loopback WebView. */
final class WebBackBridge {

    static final String EVENT_NAME = "dsh:native-back";

    private static final String DISPATCH_SCRIPT = """
            (() => {
              try {
                const nativeBack = new CustomEvent('dsh:native-back', { cancelable: true });
                window.dispatchEvent(nativeBack);
                if (nativeBack.defaultPrevented) return true;
                const visible = element => {
                  if (!(element instanceof HTMLElement) || element.hidden
                      || element.getAttribute('aria-hidden') === 'true') return false;
                  const style = getComputedStyle(element);
                  return style.display !== 'none' && style.visibility !== 'hidden'
                    && (element.getClientRects().length > 0 || style.position === 'fixed');
                };
                const layerOpen = [...document.querySelectorAll(
                  '[role="dialog"][aria-modal], [role="menu"], '
                  + '[data-sidebar-drawer]:not([aria-hidden="true"]), '
                  + '[data-agent-rp-workbench-layer]'
                )].some(visible);
                document.dispatchEvent(new KeyboardEvent('keydown', {
                  key: 'Escape', code: 'Escape', bubbles: true, cancelable: true,
                }));
                return layerOpen;
              } catch (_error) {
                return false;
              }
            })()
            """;

    private WebBackBridge() {
    }

    static String dispatchScript() {
        return DISPATCH_SCRIPT;
    }

    /** WebView encodes a JavaScript boolean result as the literal true/false. */
    static boolean wasHandled(String javascriptResult) {
        return javascriptResult != null && "true".equals(javascriptResult.trim());
    }
}
