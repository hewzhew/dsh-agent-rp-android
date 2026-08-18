package com.deepseekharness.app;

/** Immutable readiness result for one Agent RP mobile-host probe. */
public final class StartupReadiness {

    /** Ordered startup stages used to report the first unresolved dependency. */
    public enum Phase {
        PROCESS,
        HTTP,
        NATIVE_HOST,
        NATIVE_DISCOVERY,
        READY
    }

    private final boolean processAlive;
    private final int httpStatus;
    private final boolean nativeHostRunning;
    private final long manifestReadCount;
    private final boolean externalDevelopment;

    /**
     * Creates one readiness result.
     *
     * @param processAlive whether the Android-managed DSH process is alive
     * @param httpStatus last loopback HTTP status, or {@code 0} when unreachable
     * @param nativeHostRunning whether the Android native-host listener is alive
     * @param manifestReadCount number of completed native capability manifest reads
     */
    public StartupReadiness(boolean processAlive, int httpStatus,
                            boolean nativeHostRunning, long manifestReadCount) {
        this(processAlive, httpStatus, nativeHostRunning, manifestReadCount, false);
    }

    private StartupReadiness(boolean processAlive, int httpStatus,
                             boolean nativeHostRunning, long manifestReadCount,
                             boolean externalDevelopment) {
        this.processAlive = processAlive;
        this.httpStatus = httpStatus;
        this.nativeHostRunning = nativeHostRunning;
        this.manifestReadCount = Math.max(0, manifestReadCount);
        this.externalDevelopment = externalDevelopment;
    }

    /** Creates readiness for a desktop-hosted Agent RP development server. */
    public static StartupReadiness externalDevelopment(int agentRpHttpStatus) {
        return new StartupReadiness(false, agentRpHttpStatus, false, 0, true);
    }

    /** @return whether the Android-managed DSH process is alive */
    public boolean isProcessAlive() {
        return processAlive;
    }

    /** @return last loopback HTTP status, or {@code 0} when unreachable */
    public int getHttpStatus() {
        return httpStatus;
    }

    /** @return whether the Web UI returned HTTP 200 */
    public boolean isHttpReady() {
        return httpStatus == 200;
    }

    /** @return whether the Android native-host listener is alive */
    public boolean isNativeHostRunning() {
        return nativeHostRunning;
    }

    /** @return number of completed native capability manifest reads */
    public long getManifestReadCount() {
        return manifestReadCount;
    }

    /** @return the first unresolved startup dependency, or {@link Phase#READY} */
    public Phase getPhase() {
        if (externalDevelopment) return isHttpReady() ? Phase.READY : Phase.HTTP;
        if (!processAlive) return Phase.PROCESS;
        if (!isHttpReady()) return Phase.HTTP;
        if (!nativeHostRunning) return Phase.NATIVE_HOST;
        if (manifestReadCount == 0) return Phase.NATIVE_DISCOVERY;
        return Phase.READY;
    }

    /** @return whether Agent RP may safely open the local Web UI */
    public boolean isReady() {
        return getPhase() == Phase.READY;
    }

    /** @return concise Chinese text for the current startup stage */
    public String describe() {
        if (externalDevelopment) {
            return isHttpReady()
                    ? "Agent RP 开发服务已连接（不经过 APK、PRoot 或手机 Node）"
                    : httpStatus == 0
                    ? "等待电脑上的 Agent RP 开发服务与 USB 端口转发"
                    : "Agent RP 开发接口返回 HTTP " + httpStatus;
        }
        switch (getPhase()) {
            case PROCESS:
                return "等待 DSH 进程启动";
            case HTTP:
                return httpStatus == 0
                        ? "DSH 进程已启动，等待 Web UI 响应"
                        : "DSH 进程已启动，Web UI 返回 HTTP " + httpStatus;
            case NATIVE_HOST:
                return "Web UI 已响应，Native Host 未运行";
            case NATIVE_DISCOVERY:
                return "Web UI 已响应，等待 Agent RP 读取原生能力";
            case READY:
                return "Agent RP 已就绪（进程、Web UI、原生能力均通过）";
            default:
                throw new AssertionError("Unknown startup phase");
        }
    }
}
