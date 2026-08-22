package com.deepseekharness.app;

import org.json.JSONException;
import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class TaskLifecycleProtocolTest {

    @Test
    public void parsesOnlyStrictSessionStatusFrames() throws Exception {
        TaskLifecycleProtocol.SessionStatus status = TaskLifecycleProtocol.parseStatusFrame(
                "{\"type\":\"server-request\",\"rpcId\":\"1\","
                        + "\"method\":\"host/session-status\",\"payload\":{"
                        + "\"type\":\"host/session-status\",\"sessionId\":\"s1\","
                        + "\"running\":true}}");

        assertTrue(status != null && status.isRunning());
        assertTrue(status != null && "s1".equals(status.getSessionId()));
        assertNull(TaskLifecycleProtocol.parseStatusFrame(
                "{\"type\":\"server-request\",\"method\":\"host/session-added\","
                        + "\"payload\":{\"type\":\"host/session-added\"}}"));
        assertNull(TaskLifecycleProtocol.parseStatusFrame(
                "{\"type\":\"server-request\",\"method\":\"host/session-status\","
                        + "\"payload\":{\"type\":\"host/session-status\","
                        + "\"sessionId\":\"s1\",\"running\":\"true\"}}"));
    }

    @Test
    public void readsTheAuthoritativeRunningBaseline() throws Exception {
        Set<String> running = TaskLifecycleProtocol.parseRunningSessions(
                "{\"type\":\"server-response\",\"rpcId\":\"1\",\"result\":{"
                        + "\"ok\":true,\"value\":{\"items\":["
                        + "{\"sessionId\":\"active\",\"running\":true},"
                        + "{\"sessionId\":\"idle\",\"running\":false}]}}}");

        assertTrue(running.contains("active"));
        assertFalse(running.contains("idle"));
        assertThrows(JSONException.class, () -> TaskLifecycleProtocol.parseRunningSessions(
                "{\"type\":\"server-response\",\"result\":{\"ok\":false}}"));
    }

    @Test
    public void completesOnlyABalancedObservedRun() {
        TaskLifecycleTracker tracker = new TaskLifecycleTracker();
        TaskLifecycleProtocol.SessionStatus running =
                new TaskLifecycleProtocol.SessionStatus("s1", true);
        TaskLifecycleProtocol.SessionStatus idle =
                new TaskLifecycleProtocol.SessionStatus("s1", false);

        assertFalse(tracker.accept(idle));
        assertFalse(tracker.accept(running));
        assertTrue(tracker.accept(idle));
        assertFalse(tracker.accept(idle));

        tracker.replaceRunning(Set.of("s2"));
        assertTrue(tracker.accept(new TaskLifecycleProtocol.SessionStatus("s2", false)));
        tracker.clear();
        assertFalse(tracker.accept(new TaskLifecycleProtocol.SessionStatus("s2", false)));
    }
}
