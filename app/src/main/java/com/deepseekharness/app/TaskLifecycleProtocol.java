package com.deepseekharness.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** Parses the public DSH host lifecycle wire format used by {@link TaskNotifier}. */
final class TaskLifecycleProtocol {

    private TaskLifecycleProtocol() {
    }

    /** One authoritative running-state transition from the {@code /api/events.host} WebSocket. */
    static final class SessionStatus {
        private final String sessionId;
        private final boolean running;

        SessionStatus(String sessionId, boolean running) {
            this.sessionId = sessionId;
            this.running = running;
        }

        String getSessionId() {
            return sessionId;
        }

        boolean isRunning() {
            return running;
        }
    }

    /**
     * Parses one WebSocket text frame, returning only the public host/session-status frame.
     * Other host frames are deliberately ignored.
     */
    static SessionStatus parseStatusFrame(String json) throws JSONException {
        JSONObject envelope = new JSONObject(json);
        if (!"server-request".equals(envelope.optString("type"))
                || !"host/session-status".equals(envelope.optString("method"))) {
            return null;
        }
        JSONObject payload = envelope.optJSONObject("payload");
        if (payload == null || !"host/session-status".equals(payload.optString("type"))) {
            return null;
        }
        Object rawSessionId = payload.opt("sessionId");
        Object running = payload.opt("running");
        if (!(rawSessionId instanceof String) || !(running instanceof Boolean)) return null;
        String sessionId = ((String) rawSessionId).trim();
        return sessionId.isEmpty() ? null : new SessionStatus(sessionId, (Boolean) running);
    }

    /** Parses the successful public session.list response into its running-session baseline. */
    static Set<String> parseRunningSessions(String json) throws JSONException {
        JSONObject envelope = new JSONObject(json);
        JSONObject result = envelope.optJSONObject("result");
        if (!"server-response".equals(envelope.optString("type"))
                || result == null || !Boolean.TRUE.equals(result.opt("ok"))) {
            throw new JSONException("session.list did not return a successful server response");
        }
        JSONObject value = result.optJSONObject("value");
        JSONArray items = value == null ? null : value.optJSONArray("items");
        if (items == null) throw new JSONException("session.list response has no items array");

        Set<String> runningSessions = new HashSet<>();
        for (int index = 0; index < items.length(); index++) {
            JSONObject item = items.optJSONObject(index);
            if (item == null) throw new JSONException("session.list item is not an object");
            Object rawSessionId = item.opt("sessionId");
            Object running = item.opt("running");
            if (!(rawSessionId instanceof String) || !(running instanceof Boolean)) {
                throw new JSONException("session.list item has an invalid status");
            }
            String sessionId = ((String) rawSessionId).trim();
            if (sessionId.isEmpty()) throw new JSONException("session.list item has an empty id");
            if ((Boolean) running) runningSessions.add(sessionId);
        }
        return runningSessions;
    }
}

/** Tracks balanced running-to-idle transitions without inventing time-based completion. */
final class TaskLifecycleTracker {
    private final Set<String> runningSessions = new HashSet<>();

    synchronized void replaceRunning(Collection<String> sessionIds) {
        runningSessions.clear();
        runningSessions.addAll(sessionIds);
    }

    synchronized void clear() {
        runningSessions.clear();
    }

    /** @return true only when this event closes a run observed by this tracker */
    synchronized boolean accept(TaskLifecycleProtocol.SessionStatus status) {
        if (status.isRunning()) {
            runningSessions.add(status.getSessionId());
            return false;
        }
        return runningSessions.remove(status.getSessionId());
    }
}
