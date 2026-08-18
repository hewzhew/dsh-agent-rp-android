package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DiagnosticSanitizerTest {

    @Test
    public void removesConfiguredAndHeaderSecrets() {
        String output = DiagnosticSanitizer.sanitize(
                "api_key=top-secret\nAuthorization: Bearer another-secret\n", "top-secret", false);
        assertFalse(output.contains("top-secret"));
        assertFalse(output.contains("another-secret"));
        assertTrue(output.contains("<redacted>"));
    }

    @Test
    public void omitsLikelyConversationPayloadsFromLogs() {
        String output = DiagnosticSanitizer.sanitize(
                "startup ok\n{\"messages\":[{\"content\":\"private text\"}]}\nstack trace", "", true);
        assertTrue(output.contains("startup ok"));
        assertTrue(output.contains("日志行已省略"));
        assertFalse(output.contains("private text"));
    }
}
