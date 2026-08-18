package com.deepseekharness.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class StartupReadinessTest {

    @Test
    public void reportsFirstUnresolvedStartupDependency() {
        assertEquals(StartupReadiness.Phase.PROCESS,
                new StartupReadiness(false, 0, false, 0).getPhase());
        assertEquals(StartupReadiness.Phase.HTTP,
                new StartupReadiness(true, 0, true, 0).getPhase());
        assertEquals(StartupReadiness.Phase.NATIVE_HOST,
                new StartupReadiness(true, 200, false, 0).getPhase());
        assertEquals(StartupReadiness.Phase.NATIVE_DISCOVERY,
                new StartupReadiness(true, 200, true, 0).getPhase());
        assertEquals(StartupReadiness.Phase.READY,
                new StartupReadiness(true, 200, true, 1).getPhase());
    }

    @Test
    public void requiresExactHttp200AndManifestRead() {
        assertFalse(new StartupReadiness(true, 204, true, 1).isReady());
        assertFalse(new StartupReadiness(true, 200, true, 0).isReady());
        assertTrue(new StartupReadiness(true, 200, true, 3).isReady());
    }

    @Test
    public void describesActionableWaitState() {
        assertEquals("DSH 进程已启动，等待 Web UI 响应",
                new StartupReadiness(true, 0, true, 0).describe());
        assertEquals("Web UI 已响应，等待 Agent RP 读取原生能力",
                new StartupReadiness(true, 200, true, 0).describe());
    }

    @Test
    public void externalDevelopmentRequiresOnlyTheRealAgentRpEndpoint() {
        StartupReadiness waiting = StartupReadiness.externalDevelopment(0);
        StartupReadiness ready = StartupReadiness.externalDevelopment(200);

        assertEquals(StartupReadiness.Phase.HTTP, waiting.getPhase());
        assertFalse(waiting.isReady());
        assertEquals(StartupReadiness.Phase.READY, ready.getPhase());
        assertTrue(ready.isReady());
        assertEquals("Agent RP 开发服务已连接（不经过 APK、PRoot 或手机 Node）",
                ready.describe());
    }
}
