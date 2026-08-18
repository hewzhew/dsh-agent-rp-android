package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class RuntimeModeTest {

    @Test
    public void parsesEveryDeclaredFlavorMode() {
        assertEquals(RuntimeMode.Kind.EMBEDDED, RuntimeMode.parse("embedded"));
        assertEquals(RuntimeMode.Kind.EXTERNAL_DEV, RuntimeMode.parse("external-dev"));
        assertEquals(RuntimeMode.Kind.FIXTURE, RuntimeMode.parse("fixture"));
    }

    @Test
    public void rejectsUnknownBuildMode() {
        assertThrows(IllegalStateException.class, () -> RuntimeMode.parse("legacy"));
    }
}
