package com.deepseekharness.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 核心控制器：分步安装（rootfs / 基础工具 / Node / deepseek-harness，每步可单独
 * 重装或更新，多镜像自动测速选最快源）、一键补装、Web UI 启停。
 *
 * 进度/错误状态保存在单例中，通过 {@link StateListener} 通知 UI；
 * Fragment 切换时状态不丢失，避免异步回调打到已销毁视图上。
 */
public class HarnessController {

    // ================= 分步安装步骤 =================
    public static final int STEP_ROOTFS = 1;
    public static final int STEP_TOOLS = 2;
    public static final int STEP_NODE = 3;
    public static final int STEP_PNPM = 4;
    public static final int STEP_HARNESS = 5;
    public static final int STEP_RUNTIME = 6;

    // ================= 下载任务（用于源选择记忆） =================
    public static final int TASK_ROOTFS = 1;
    public static final int TASK_NODE = 2;

    private static final String PREFS = "deepseekharness";
    private static final String PREF_STEP_CACHE_MASK = "step_cache_mask";
    private static final String PREF_STEP_CACHE_SIGNATURE = "step_cache_signature";
    private static HarnessController instance;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ExecutorService WEB_IO = Executors.newSingleThreadExecutor();

    private final Context appContext;
    private final SharedPreferences prefs;
    private final SecureConfigStore secureConfig;
    private final ProotBootstrap proot;
    private final MockHarnessServer mockWeb = new MockHarnessServer();
    private final Object nativeHostLock = new Object();
    private volatile NativeHostServer nativeHost;

    // ================= 进度/错误状态（跨 Fragment 保持） =================
    public interface StateListener {
        void onStateChanged();
    }

    private final List<StateListener> stateListeners = new CopyOnWriteArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile String stage = "";
    private volatile int percent = 0;
    private volatile String message = "";
    private volatile String error = "";
    private volatile boolean busy = false;
    private volatile int currentStep = 0;
    private volatile Process webProcess;
    private final java.util.concurrent.atomic.AtomicLong webGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    /** 进度持久化节流用时间戳 */
    private volatile long lastStageWriteTs = 0;

    // ===== 步骤状态缓存（UI 频繁查询，其内部会起 proot 检查，慢） =====
    /** 步骤缓存时间戳，-1 表示无效需重算 */
    private volatile long stepCacheTs = -1;
    private final boolean[] stepCache = new boolean[7];
    private volatile boolean stepCacheKnown = false;
    private volatile long lastStepProbeDurationMs = 0;

    /** 使步骤缓存失效：安装结束/空闲时调用，让 UI 拿到最新状态 */
    private void invalidateStepCache() {
        stepCacheTs = -1;
    }

    // ===== 下载源自选（测速 → 弹窗等待用户选择） =====
    private final Object sourceLock = new Object();
    private volatile boolean awaitingSource = false;
    private volatile int sourceChoice = -1;
    private volatile int pendingTask = 0;
    private volatile String[] pendingUrls = null;
    private volatile long[] pendingLat = null;

    public static synchronized HarnessController get(Context ctx) {
        if (instance == null) {
            instance = new HarnessController(ctx.getApplicationContext());
        }
        return instance;
    }

    private HarnessController(Context ctx) {
        this.appContext = ctx;
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.secureConfig = new SecureConfigStore(ctx);
        this.proot = new ProotBootstrap(ctx);
        restoreStepCache();
    }

    public void addStateListener(StateListener l) { stateListeners.add(l); }
    public void removeStateListener(StateListener l) { stateListeners.remove(l); }
    public String getStage() { return stage; }
    public int getPercent() { return percent; }
    public String getMessage() { return message; }
    public String getError() { return error; }
    public boolean isBusy() { return busy; }
    /** 当前正在执行的步骤（0 = 空闲） */
    public int getCurrentStep() { return currentStep; }

    private void setState(String stage, int percent, String msg, String err, boolean b) {
        this.stage = stage;
        this.percent = percent;
        this.message = msg;
        this.error = err;
        this.busy = b;
        // 持久化进度，闪退后下次启动可定位中断步骤（节流：最多 2 秒写一次，避免磁盘 IO 卡顿）
        if (!stage.isEmpty()) {
            long now = System.currentTimeMillis();
            if (now - lastStageWriteTs > 2000) {
                lastStageWriteTs = now;
                prefs.edit().putString("last_stage", stage + " " + percent + "%").apply();
            }
        }
        if (err != null && !err.isEmpty()) {
            prefs.edit().putString("last_error", err).apply();
        }
        notifyStateListeners();
        // 空闲时（busy=false）步骤状态可能已变化，失效缓存让 UI 下次查到最新值；
        // busy 期间步骤不变，保留缓存避免每次进度广播都重查 proot（否则极卡）
        if (!b) {
            invalidateStepCache();
        }
    }

    /** 状态可能在工作线程变更，所有观察者统一切回主线程。 */
    private void notifyStateListeners() {
        mainHandler.post(() -> {
            for (StateListener l : stateListeners) l.onStateChanged();
        });
    }

    public String getLastStage() { return prefs.getString("last_stage", ""); }
    public String getLastError() { return prefs.getString("last_error", ""); }

    private void setProgress(String stage, int percent) {
        setState(stage, percent, "", "", true);
    }

    /** 生成可读的错误描述（含异常类名与堆栈首帧，便于排查） */
    private static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.getClass().getSimpleName()).append(": ").append(e.getMessage());
        StackTraceElement[] st = e.getStackTrace();
        if (st != null && st.length > 0) {
            sb.append("\n    at ").append(st[0].toString());
        }
        return sb.toString();
    }

    /** 报错文案统一附加 App 版本号（方便确认用户是否用新版 APK） */
    private String errMsg(String prefix, Throwable e) {
        String v = "?";
        try {
            v = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        return prefix + "（DSHA v" + v + "）" + describe(e);
    }

    /** 步骤显示名 */
    public static String stepName(int step) {
        switch (step) {
            case STEP_ROOTFS: return "① Linux 环境（rootfs）";
            case STEP_TOOLS: return "② 基础工具（apt）";
            case STEP_NODE: return "③ Node.js";
            case STEP_PNPM: return "④ Node 附加工具（pnpm/node-gyp）";
            case STEP_HARNESS: return "⑤ DSH 核心";
            case STEP_RUNTIME: return "⑥ Agent RP 移动端集成";
        }
        return "步骤 " + step;
    }

    /** 从 URL 取主机名（进度显示用） */
    private static String hostOf(String url) {
        try {
            String h = new java.net.URI(url).getHost();
            return h != null ? h : url;
        } catch (Exception e) {
            return url;
        }
    }

    // ================= 配置读写 =================
    public String getApiKey() { return secureConfig.getApiKey(); }
    public boolean hasApiKey() { return secureConfig.hasApiKey(); }
    public void setApiKey(String v) { secureConfig.setApiKey(v); }

    public String getPort() {
        if (RuntimeMode.isExternalDev()) {
            return String.valueOf(BuildConfig.DEV_SERVER_PORT);
        }
        // 兜底校验：空/非数字/越界全部回退默认 3080（否则 --port 后是空串导致启动失败）
        String p = prefs.getString("port", "3080");
        if (p == null) return "3080";
        String t = p.trim();
        if (t.isEmpty()) return "3080";
        try {
            int n = Integer.parseInt(t);
            if (n < 1 || n > 65535) return "3080";
            return String.valueOf(n);
        } catch (Exception e) {
            return "3080";
        }
    }

    private int parsePort() {
        try {
            return Integer.parseInt(getPort());
        } catch (Exception e) {
            return 3080;
        }
    }
    public void setPort(String v) { prefs.edit().putString("port", v).apply(); }

    public String getModel() { return prefs.getString("model", "deepseek-v4-flash"); }
    public void setModel(String v) { prefs.edit().putString("model", v).apply(); }

    public String getPermissionMode() { return prefs.getString("permission_mode", "workspace-write"); }
    public void setPermissionMode(String v) { prefs.edit().putString("permission_mode", v).apply(); }

    public String getWorkdir() { return prefs.getString("workdir", "deepseek-harness"); }
    public void setWorkdir(String v) { prefs.edit().putString("workdir", v).apply(); }

    public String effectiveApiKey() {
        return getApiKey();
    }

    public ProotBootstrap getProot() { return proot; }

    /** 是否已安装清单固定的全局 DSH 命令。 */
    public boolean isHarnessInstalled() {
        if (!RuntimeMode.isEmbedded()) return true;
        return isHarnessCoreReady();
    }

    /** Web UI 进程是否在运行 */
    public boolean isWebRunning() {
        if (BuildConfig.MOCK_RUNTIME) return mockWeb.isRunning();
        if (RuntimeMode.isExternalDev()) return true;
        return webProcess != null && webProcess.isAlive();
    }

    /** Captures process, HTTP, and native-host readiness without exposing the discovery endpoint. */
    public StartupReadiness captureStartupReadiness() {
        if (RuntimeMode.isExternalDev()) {
            return StartupReadiness.externalDevelopment(
                    probeWebHttpStatus("/api/agent-rp/characters"));
        }
        boolean processAlive = isWebRunning();
        int httpStatus = probeWebHttpStatus("/");
        NativeHostServer server;
        synchronized (nativeHostLock) {
            server = nativeHost;
        }
        boolean hostRunning = server != null && server.isRunning();
        long reads = hostRunning ? server.manifestReadCount() : 0;
        if (BuildConfig.MOCK_RUNTIME && processAlive && httpStatus == 200 && hostRunning) {
            reads = Math.max(1, reads);
        }
        return new StartupReadiness(processAlive, httpStatus, hostRunning, reads);
    }

    /** Returns the local Web UI status, or {@code 0} when it cannot be reached. */
    private int probeWebHttpStatus(String path) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + getPort() + path).openConnection();
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(1500);
            connection.setInstanceFollowRedirects(false);
            return connection.getResponseCode();
        } catch (Exception ignored) {
            return 0;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** 返回不包含 endpoint 的原生宿主发现诊断。 */
    public String getNativeHostStatus() {
        if (RuntimeMode.isExternalDev()) {
            return "原生能力：电脑开发模式（不启动手机 PRoot 或 Native Host）";
        }
        NativeHostServer server;
        synchronized (nativeHostLock) {
            server = nativeHost;
        }
        if (server == null || !server.isRunning()) return "Native Host：未运行";
        long reads = server.manifestReadCount();
        if (reads == 0) {
            return "Native Host：等待能力清单读取 · "
                    + NativeHostManifest.PROTOCOL_ID + "/" + NativeHostManifest.PROTOCOL_VERSION;
        }
        return "Native Host：能力清单已读取 " + reads + " 次 · "
                + NativeHostManifest.PROTOCOL_ID + "/" + NativeHostManifest.PROTOCOL_VERSION;
    }

    // ================= 分步安装 =================

    /** 一键安装：按顺序补装尚未完成的步骤 */
    public void install() {
        if (RuntimeMode.isExternalDev()) {
            setState("", 100, "开发版由电脑提供 DSH 与 Agent RP，手机无需安装运行时", "", false);
            return;
        }
        if (BuildConfig.MOCK_RUNTIME) {
            setState("", 100, "Mock runtime 已就绪", "", false);
            return;
        }
        if (busy) return;
        invalidateStepCache(); // 重新判定安装状态
        IO.execute(() -> {
            try {
                for (int s = STEP_ROOTFS; s <= STEP_RUNTIME; s++) {
                    if (!isStepDone(s)) runInstallStep(s);
                }
                setState("", 100, "全部安装完成，可到「启动」页启动 Web UI", "", false);
            } catch (Throwable e) {
                setState("", 0, "", errMsg("安装出错：", e), false);
            }
        });
    }

    /** 单独执行一个步骤（已完成则视为重装/更新） */
    public void installStep(int step) {
        if (RuntimeMode.isExternalDev()) {
            setState("", 100, "开发版不使用手机安装步骤", "", false);
            return;
        }
        if (BuildConfig.MOCK_RUNTIME) {
            setState("", 100, "「" + stepName(step) + "」Mock 验收通过", "", false);
            return;
        }
        if (busy) return;
        invalidateStepCache(); // 重新判定安装状态
        IO.execute(() -> {
            try {
                runInstallStep(step);
                setState("", 100, "「" + stepName(step) + "」完成", "", false);
            } catch (Throwable e) {
                setState("", 0, "", errMsg("安装出错：", e), false);
            }
        });
    }

    /** 步骤是否已完成（UI 打勾用）。内部全部走缓存：步骤一旦装完在缓存有效期内不变 */
    public boolean isStepDone(int step) {
        return stepDoneSnapshot()[step];
    }

    /**
     * 批量查询 6 个步骤是否完成（下标 1~6 对应 STEP_*；0 恒 false）。
     * 结果带缓存：busy 期间避免重复起 proot 检查（起一次 rootfs 子进程很慢）；
     * 缓存 5 秒自然过期，或安装结束（busy=false）被 setState 主动失效。
     */
    public boolean[] stepDoneSnapshot() {
        return stepDoneSnapshot(true);
    }

    /** 只读当前步骤缓存（不触发重算，主线程安全零耗时）；未初始化时返回全 false */
    public boolean[] peekStepCache() {
        synchronized (stepCache) {
            return stepCache.clone();
        }
    }

    /** Returns whether the cached values came from a completed probe for this APK runtime. */
    public boolean hasStepCache() {
        return stepCacheKnown;
    }

    /** Returns the duration of the latest completed installation probe. */
    public long getLastStepProbeDurationMs() {
        return lastStepProbeDurationMs;
    }

    /** Clears installation facts after the owned rootfs is removed. */
    public void clearStepCache() {
        synchronized (stepCache) {
            java.util.Arrays.fill(stepCache, false);
            stepCacheTs = -1;
            stepCacheKnown = false;
        }
        prefs.edit().remove(PREF_STEP_CACHE_MASK).remove(PREF_STEP_CACHE_SIGNATURE).apply();
    }

    /**
     * 批量查询 6 个步骤是否完成（下标 1~6 对应 STEP_*；0 恒 false）。
     * 结果带缓存：busy 期间避免重复起 proot 检查（起一次 rootfs 子进程很慢）；
     * 缓存 5 秒自然过期，或安装结束（busy=false）被 setState 主动失效。
     * @param allowCompute 是否允许缓存过期时重算（false 时只返回缓存，不重算）
     */
    private boolean[] stepDoneSnapshot(boolean allowCompute) {
        if (BuildConfig.MOCK_RUNTIME) {
            boolean[] ready = new boolean[7];
            for (int step = STEP_ROOTFS; step <= STEP_RUNTIME; step++) ready[step] = true;
            return ready;
        }
        long ts = stepCacheTs;
        if (ts >= 0 && System.currentTimeMillis() - ts < 5000) {
            return stepCache.clone(); // 缓存内，直接返回副本
        }
        if (!allowCompute) {
            synchronized (stepCache) { // 只读：短锁，零耗时
                return stepCache.clone();
            }
        }
        synchronized (stepCache) {
            // 双重检查（短锁）
            long ts2 = stepCacheTs;
            if (ts2 >= 0 && System.currentTimeMillis() - ts2 < 5000) {
                return stepCache.clone();
            }
        }
        // 重算不持锁。安装状态均可从 App 私有 rootfs 直接读取，不需要为每一项启动 PRoot。
        long probeStartedAt = android.os.SystemClock.elapsedRealtime();
        boolean r1 = proot.isInstalled();
        boolean r2 = toolsInstalled();
        boolean r3 = guestEntryExists("/usr/local/bin/node")
                && guestEntryExists("/usr/local/bin/npm");
        boolean r4 = pnpmExtrasReady();
        boolean r5 = isHarnessCoreReady();
        boolean r6 = agentRpIntegrationReady();
        boolean[] completed;
        synchronized (stepCache) {
            stepCache[STEP_ROOTFS] = r1;
            stepCache[STEP_TOOLS] = r2;
            stepCache[STEP_NODE] = r3;
            stepCache[STEP_PNPM] = r4;
            stepCache[STEP_HARNESS] = r5;
            stepCache[STEP_RUNTIME] = r6;
            stepCache[0] = false;
            stepCacheTs = System.currentTimeMillis();
            stepCacheKnown = true;
            completed = stepCache.clone();
        }
        lastStepProbeDurationMs = Math.max(0,
                android.os.SystemClock.elapsedRealtime() - probeStartedAt);
        persistStepCache(completed);
        return completed;
    }

    /** 第 ⑤ 步完成判定：固定 DSH runtime 与最终 launcher 均已就绪。 */
    private boolean isHarnessCoreReady() {
        return guestEntryExists("/usr/local/bin/dsh")
                && RuntimeManifest.DSH_VERSION.equals(packageVersion(
                RuntimeManifest.DSH_RUNTIME_GUEST
                        + "/node_modules/@deepseek-ai/dsh/package.json"))
                && guestTextMatches(RuntimeManifest.AGENT_HOST_CAPABILITY_MARKER_GUEST,
                RuntimeManifest.AGENT_HOST_RUNNER_VERSION);
    }

    private String packageVersion(String guestManifestPath) {
        org.json.JSONObject manifest = readJsonManifest(rootfsFileFromGuest(guestManifestPath));
        return manifest == null ? "" : manifest.optString("version", "");
    }

    private boolean guestEntryExists(String guestPath) {
        return Files.exists(rootfsFileFromGuest(guestPath).toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private boolean guestTextMatches(String guestPath, String expected) {
        File file = rootfsFileFromGuest(guestPath);
        if (!file.isFile()) return false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            return expected.equals(reader.readLine());
        } catch (IOException ignored) {
            return false;
        }
    }

    private String stepCacheSignature() {
        return RuntimeManifest.PNPM_VERSION + "|" + RuntimeManifest.DSH_VERSION
                + "|" + RuntimeManifest.AGENT_HOST_RUNNER_VERSION
                + "|" + RuntimeManifest.AGENT_RP_PACKAGE_VERSION
                + "|" + RuntimeManifest.NATIVE_HOST_PACKAGE_VERSION;
    }

    private void restoreStepCache() {
        if (!stepCacheSignature().equals(prefs.getString(PREF_STEP_CACHE_SIGNATURE, ""))) return;
        int mask = prefs.getInt(PREF_STEP_CACHE_MASK, -1);
        if (mask < 0) return;
        synchronized (stepCache) {
            for (int step = STEP_ROOTFS; step <= STEP_RUNTIME; step++) {
                stepCache[step] = (mask & (1 << step)) != 0;
            }
            stepCache[0] = false;
            // A restored value is useful immediately but intentionally stale so the background probe verifies it.
            stepCacheTs = 0;
            stepCacheKnown = true;
        }
    }

    private void persistStepCache(boolean[] values) {
        int mask = 0;
        for (int step = STEP_ROOTFS; step <= STEP_RUNTIME; step++) {
            if (step < values.length && values[step]) mask |= 1 << step;
        }
        prefs.edit().putInt(PREF_STEP_CACHE_MASK, mask)
                .putString(PREF_STEP_CACHE_SIGNATURE, stepCacheSignature()).apply();
    }

    /** 检查文件是否为有效的 xz 压缩包（魔数 FD 37 7A 58 5A） */
    public boolean validXz(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            return in.read() == 0xfd && in.read() == 0x37 && in.read() == 0x7a
                    && in.read() == 0x58 && in.read() == 0x5a;
        } catch (Exception e) {
            return false;
        }
    }

    /** 检查文件是否为有效的 gzip 包（校验魔数 0x1f 0x8b） */
    private boolean validGzip(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            return in.read() == 0x1f && in.read() == 0x8b;
        } catch (Exception e) {
            return false;
        }
    }

    /** rootfs 内基础工具是否齐备 */
    private boolean toolsInstalled() {
        return guestEntryExists("/usr/bin/curl") && guestEntryExists("/usr/bin/git")
                && guestEntryExists("/usr/bin/python3") && guestEntryExists("/usr/bin/make")
                && guestEntryExists("/usr/bin/gcc") && guestEntryExists("/usr/bin/xz");
    }

    private void runInstallStep(int step) throws Exception {
        currentStep = step;
        try {
            switch (step) {
                case STEP_ROOTFS: installRootfs(); break;
                case STEP_TOOLS: installTools(); break;
                case STEP_NODE: installNode(); break;
                case STEP_PNPM: installPnpmExtras(); break;
                case STEP_HARNESS: installHarness(); break;
                case STEP_RUNTIME: installRuntimeCompatibility(); break;
                default: throw new Exception("未知步骤：" + step);
            }
        } finally {
            currentStep = 0;
        }
    }

    private void requireRootfs() throws Exception {
        if (!proot.isInstalled()) {
            throw new Exception("前置步骤未完成，请先执行 ① Linux 环境（rootfs）");
        }
    }

    private void requireTools() throws Exception {
        if (!toolsInstalled()) {
            throw new Exception("前置步骤未完成，请先执行 ② 基础工具（apt）");
        }
    }

    /** ① rootfs：测速下载 → 解压 → 冒烟测试（全局进度 0~59） */
    /** ④ Node 附加工具（pnpm + node-gyp）安装：独立可重跑步骤 */
    private void installPnpmExtras() throws Exception {
        requireRootfs();
        requireTools();
        setProgress("安装 Node 附加工具（pnpm / node-gyp）", 90);
        if (RuntimeManifest.PNPM_VERSION.equals(packageVersion(
                "/usr/local/lib/node_modules/pnpm/package.json"))) {
            setProgress("pnpm " + RuntimeManifest.PNPM_VERSION + " 已就绪", 91);
        } else {
            runStep("安装 pnpm " + RuntimeManifest.PNPM_VERSION, 91,
                    "npm install -g pnpm@" + RuntimeManifest.PNPM_VERSION
                            + " --registry=https://registry.npmmirror.com 2>&1 | tail -3");
        }
        runStep("安装 node-gyp（node-pty 编译必需）", 95,
                "(node-gyp --version >/dev/null 2>&1 && echo 'node-gyp 已就绪') || " +
                "npm install -g node-gyp --registry=https://registry.npmmirror.com 2>&1 | tail -3");
        setProgress("Node 附加工具就绪", 100);
    }

    /** ④ pnpm / node-gyp 是否就绪 */
    private boolean pnpmExtrasReady() {
        return guestEntryExists("/usr/local/bin/pnpm")
                && RuntimeManifest.PNPM_VERSION.equals(packageVersion(
                "/usr/local/lib/node_modules/pnpm/package.json"))
                && guestEntryExists("/usr/local/bin/node-gyp");
    }

    /** ⑥ 准备 Agent RP 移动端集成及可审计运行时文件。 */
    private void installRuntimeCompatibility() throws Exception {
        requireRootfs();
        if (!isHarnessCoreReady()) {
            throw new Exception("前置步骤未完成，请先执行 ⑤ DSH 核心");
        }
        setProgress("准备 Agent RP 移动端集成", 91);
        proot.ensureRuntimeFiles();
        runStep("清理旧版运行时文件", 94,
                legacyRuntimeCleanupCommand() +
                "mkdir -p /root/.codex/pets /root/.dsh/plugins");
        // 内置插件快照：只录实体目录（排除符号链接=用户安装插件），安装完成时最干净基线
        // 快照缺失时才生成（后续沿用；想重扫可删 /root/dsha-builtin.txt）
        runStep("生成内置插件快照", 98,
                "if [ ! -f /root/dsha-builtin.txt ]; then " +
                "find /root/.dsh/profiles/web/node_modules/ -maxdepth 1 \\( -type d -o -type f \\) ! -type l 2>/dev/null " +
                "| sed 's|.*/||' | grep -v '^\\.' | grep -v '\\.disabled$' > /root/dsha-builtin.txt; " +
                "echo '内置快照：'$(wc -l < /root/dsha-builtin.txt 2>/dev/null)' 项'; " +
                "else echo '内置插件快照已存在，沿用'; fi");
        installBundledNativeHost();
        installBundledAgentRp();
        setProgress("Agent RP 移动端集成完成", 100);
    }

    /** ⑥ 固定 Agent RP、Native Host 与运行时目录全部匹配当前 APK。 */
    private boolean agentRpIntegrationReady() {
        return runtimeReady()
                && bundledNativeHostPackagesReady()
                && bundledAgentRpReady()
                && bundledIntegrationFilesReady();
    }

    /** 运行时目录已准备，且旧版生成的明文凭据与后台监督脚本均不存在。 */
    private boolean runtimeReady() {
        return rootfsFileFromGuest("/root/.codex/pets").isDirectory()
                && rootfsFileFromGuest("/root/.dsh/plugins").isDirectory()
                && !guestEntryExists("/root/dsh-watchdog.sh")
                && !guestEntryExists("/root/dsh-cmd.txt")
                && !guestEntryExists("/root/" + getWorkdir() + "/.env");
    }

    private void installRootfs() throws Exception {
        setProgress("准备 proot 运行时", 2);
        proot.ensureRuntimeFiles();

        File tarball = new File(proot.getRootfsDir().getParentFile(), "rootfs.tar.gz");
        File doneMark = new File(tarball.getAbsolutePath() + ".done");

        // .done 只说明下载流结束，摘要才是完整归档的权威判定。升级安装可能留下旧版
        // 的错误归档；先清除它和标记，避免后续每个镜像都对完整长度发 Range 并返回 416。
        boolean completedDownload = doneMark.exists() && tarball.exists()
                && tarball.length() > 15L * 1024 * 1024;
        boolean haveComplete = completedDownload
                && proot.hasSha256(tarball, RuntimeManifest.ROOTFS_SHA256);
        if (doneMark.exists() && !haveComplete) {
            discardDownload(tarball, doneMark);
        }
        if (!haveComplete) {
            downloadWithPick(TASK_ROOTFS, ProotBootstrap.ROOTFS_URLS,
                    "下载 Ubuntu rootfs（~30MB）", tarball, 4, 2,
                    RuntimeManifest.ROOTFS_SHA256);
        }

        setProgress("rootfs 下载完成，正在解压（约 5~15 分钟，进度会暂时停住，请勿关闭 App）", 57);
        proot.extractRootfs(tarball);
        proot.setupResolvConf();

        // proot 冒烟测试：确认能进入 rootfs 执行命令
        String smoke = proot.smokeTest();
        if (smoke == null || !smoke.contains("SMOKE_OK")) {
            throw new Exception("proot 进入 rootfs 失败（bash 无法执行）：\n"
                    + (smoke == null ? "" : smoke)
                    + "\n\n[环境诊断]\n" + proot.diagnoseRootfs());
        }

        proot.markInstalled();
        // 解压成功后清理 tarball 与标记，释放空间
        //noinspection ResultOfMethodCallIgnored
        tarball.delete();
        //noinspection ResultOfMethodCallIgnored
        doneMark.delete();
        setProgress("环境安装完成", 59);
    }

    /** 删除已被完成标记但未通过校验的下载，失败时停止安装而不是继续错误断点。 */
    private static void discardDownload(File archive, File doneMark) throws IOException {
        if (archive.exists() && !archive.delete()) {
            throw new IOException("无法清理校验失败的下载包：" + archive.getName());
        }
        if (doneMark.exists() && !doneMark.delete()) {
            throw new IOException("无法清理下载完成标记：" + doneMark.getName());
        }
    }

    /** ② 基础工具：apt 换国内源 + 安装 curl/git/python3/make/xz（全局进度 60~69） */
    private void installTools() throws Exception {
        requireRootfs();
        // 先把 apt 源换成国内镜像（直连 ports.ubuntu.com 在国内常被重置）
        setProgress("替换 apt 国内源", 60);
        proot.execAndRead(
                "sed -i 's|ports.ubuntu.com|mirrors.tuna.tsinghua.edu.cn|g; " +
                "s|archive.ubuntu.com|mirrors.tuna.tsinghua.edu.cn|g' " +
                "/etc/apt/sources.list /etc/apt/sources.list.d/*.sources 2>/dev/null || true");
        try {
            runStep("更新 apt 源", 62, "apt-get update -y");
            runStep("安装基础工具（curl/git/python3/make/gcc/xz）", 65,
                    "apt-get install -y --no-install-recommends curl git python3 make gcc g++ xz-utils");
        } catch (Throwable e) {
            throw new Exception(e.getMessage() + "\n\n[环境诊断]\n" + proot.diagnoseRootfs());
        }
        // ca-certificates 的 postinst 在 proot 下必失败，装完基础工具后单独处理，
        // 强制移除避免 dpkg broken 状态阻塞后续 apt 操作
        try {
            proot.execAndRead(
                "apt-get install -y --no-install-recommends ca-certificates 2>/dev/null || true; " +
                "dpkg --remove --force-remove-reinstreq ca-certificates 2>/dev/null || true; " +
                "dpkg --configure -a 2>/dev/null || true");
        } catch (Throwable ignored) {
        }
        setProgress("基础工具就绪", 69);
    }

    /** ③ Node.js：测速下载到 rootfs /tmp → 解压（全局进度 70~89） */
    private void installNode() throws Exception {
        requireRootfs();
        requireTools();
        File nodePkg = new File(proot.getRootfsDir(), "tmp/node.tar.xz");
        // 完整性检查：大小 ≥40MB 且 xz 魔数正确（防下载中断的截断文件混过检查导致解压 EOF）
        boolean haveGood = nodePkg.exists() && nodePkg.length() >= 40L * 1024 * 1024
                && validXz(nodePkg)
                && proot.hasSha256(nodePkg, RuntimeManifest.NODE_SHA256);
        if (haveGood) {
            setProgress("Node.js 安装包已存在，跳过下载", 71);
        } else {
            if (nodePkg.exists()) {
                //noinspection ResultOfMethodCallIgnored
                nodePkg.delete(); // 清掉截断/损坏的旧包
            }
            downloadWithPick(TASK_NODE, ProotBootstrap.NODE_URLS, "下载 Node.js", nodePkg, 71, 6,
                    RuntimeManifest.NODE_SHA256);
        }
        runStep("安装 Node.js", 88,
                "cd /tmp && tar -xJf node.tar.xz -C /usr/local --strip-components=1");
        setProgress("Node.js 就绪", 89);
    }

    /** ⑤ 安装清单固定的 DSH 与安全插件事件补丁。 */
    private void installHarness() throws Exception {
        requireRootfs();
        if (!pnpmExtrasReady()) {
            throw new Exception("前置步骤未完成，请先执行 ④ Node 附加工具（pnpm/node-gyp）");
        }
        installPinnedHarness();
    }

    /** 字节格式化：134833152 -> "134.8MB"，1.33GB -> "1.33GB" */
    public static String fmtBytes(long bytes) {
        if (bytes <= 0) return "0B";
        if (bytes >= 1024L * 1024 * 1024)
            return String.format(java.util.Locale.US, "%.2fGB", bytes / 1073741824.0);
        if (bytes >= 1024 * 1024)
            return String.format(java.util.Locale.US, "%.1fMB", bytes / 1048576.0);
        if (bytes >= 1024)
            return String.format(java.util.Locale.US, "%.1fKB", bytes / 1024.0);
        return bytes + "B";
    }

    private void installPinnedHarness() throws Exception {
        requireRootfs();
        requireTools();
        stageAgentHostRunner();
        String runtime = shellQuote(RuntimeManifest.DSH_RUNTIME_GUEST);
        String packageRoot = shellQuote(RuntimeManifest.DSH_RUNTIME_GUEST
                + "/node_modules/@deepseek-ai/dsh");
        String pnpmBin = shellQuote(RuntimeManifest.DSH_RUNTIME_GUEST
                + "/node_modules/.bin/dsh");
        String capabilityMarker = shellQuote(RuntimeManifest.AGENT_HOST_CAPABILITY_MARKER_GUEST);
        setProgress("安装 Agent Host（DSH " + RuntimeManifest.DSH_VERSION + "）", 91);
        runStep("Agent Host 安装环境准备", 92,
                "printf 'registry=https://registry.npmmirror.com\\n' > /root/.npmrc; "
                        + "rm -rf " + runtime + "/node_modules; rm -f " + capabilityMarker);
        runStep("安装 Agent Host runner " + RuntimeManifest.AGENT_HOST_RUNNER_VERSION, 95,
                "pnpm --dir " + runtime + " install --frozen-lockfile "
                        + "--reporter=append-only 2>&1 | tail -35; "
                        + "code=${PIPESTATUS[0]}; echo \">> pnpm 退出码: $code\"; "
                        + "if [ \"$code\" != 0 ]; then "
                        + "echo 'Agent Host 安装失败，请重试或检查下载源'; exit 1; fi; "
                        + "test -f " + packageRoot + "/package.json");
        runStep("验证 Agent Host 原生模块与插件事件能力", 98,
                "node-gyp --version >/dev/null 2>&1 || npm install -g node-gyp --registry=https://registry.npmmirror.com 2>&1 | tail -2; " +
                "npty_dir=" + runtime + "/node_modules/node-pty; " +
                "if [ ! -d \"$npty_dir\" ]; then " +
                "npty_dir=$(find " + runtime + "/node_modules/.pnpm -maxdepth 4 -path '*/node-pty' -type d 2>/dev/null | head -1); fi; " +
                "if [ -z \"$npty_dir\" ]; then " +
                "echo '未找到 node-pty（说明 dsh 包没装上）'; " +
                "echo '--- DSH runtime ---'; ls " + runtime + "/node_modules 2>&1; " +
                "exit 1; fi; " +
                "if [ ! -f \"$npty_dir/build/Release/pty.node\" ] && " +
                "[ ! -f \"$npty_dir/prebuilds/linux-arm64/pty.node\" ]; then " +
                "(cd \"$npty_dir\" && node-gyp rebuild > /tmp/dsh-node-pty-gyp.log 2>&1) || " +
                "{ echo 'node-pty 编译失败：'; tail -10 /tmp/dsh-node-pty-gyp.log 2>&1; exit 1; }; fi; " +
                "(test -f \"$npty_dir/build/Release/pty.node\" || " +
                "test -f \"$npty_dir/prebuilds/linux-arm64/pty.node\") || exit 1; " +
                "rm -f /usr/local/bin/dsh; ln -s " + pnpmBin + " /usr/local/bin/dsh; " +
                "test \"$(dsh --version)\" = \"" + RuntimeManifest.DSH_VERSION + "\" || exit 1; " +
                "capability=$(cd " + runtime + " && node --input-type=module --eval \"import { Session } from '@deepseek-ai/dsh-session'; process.stdout.write(typeof Session.prototype.appendIgnorable)\" 2>/dev/null); " +
                "if [ \"$capability\" != function ]; then echo 'Agent Host 缺少安全插件事件能力'; exit 1; fi; " +
                "printf '%s\\n' " + shellQuote(RuntimeManifest.AGENT_HOST_RUNNER_VERSION)
                        + " > " + capabilityMarker + "; " +
                "rm -rf /usr/local/lib/node_modules/@deepseek-ai/dsh; " +
                "echo 'pty.node 与安全插件事件能力已就绪，Agent Host 安装完成'");
        setProgress("Agent Host " + RuntimeManifest.AGENT_HOST_RUNNER_VERSION + " 安装完成", 100);
    }

    /** Stage the lockfile and audited session patch that define the Android Agent Host. */
    private void stageAgentHostRunner() throws Exception {
        stagePinnedAsset(RuntimeManifest.AGENT_HOST_PACKAGE_ASSET,
                RuntimeManifest.AGENT_HOST_PACKAGE_GUEST,
                RuntimeManifest.AGENT_HOST_PACKAGE_SHA256, "Agent Host package manifest");
        stagePinnedAsset(RuntimeManifest.AGENT_HOST_LOCK_ASSET,
                RuntimeManifest.AGENT_HOST_LOCK_GUEST,
                RuntimeManifest.AGENT_HOST_LOCK_SHA256, "Agent Host lockfile");
        stagePinnedAsset(RuntimeManifest.AGENT_HOST_WORKSPACE_ASSET,
                RuntimeManifest.AGENT_HOST_WORKSPACE_GUEST,
                RuntimeManifest.AGENT_HOST_WORKSPACE_SHA256, "Agent Host workspace policy");
        stagePinnedAsset(RuntimeManifest.AGENT_HOST_SESSION_PATCH_ASSET,
                RuntimeManifest.AGENT_HOST_SESSION_PATCH_GUEST,
                RuntimeManifest.AGENT_HOST_SESSION_PATCH_SHA256, "Agent Host session patch");
    }

    /** 安装 Native Host Service Definition、loopback provider 与组合 patch。 */
    private void installBundledNativeHost() throws Exception {
        removeStaleNativeHostPackages();
        stageBundledNativeHostPackages();
        stageBundledNativeHostPatch();
        runStep("安装 Native Host " + RuntimeManifest.NATIVE_HOST_PACKAGE_VERSION, 99,
                bundledNativeHostInstallCommand());
    }

    /** 把 Native Host 的完整运行依赖写入 profile 私有制品目录。 */
    private void stageBundledNativeHostPackages() throws Exception {
        String seam = bundledProfileAssetPath(RuntimeManifest.NATIVE_HOST_ASSET);
        String provider = bundledProfileAssetPath(RuntimeManifest.NATIVE_HOST_HTTP_ASSET);
        stagePinnedAsset(RuntimeManifest.NATIVE_HOST_ASSET, seam,
                RuntimeManifest.NATIVE_HOST_SHA256, "Native Host Service Definition");
        stagePinnedAsset(RuntimeManifest.NATIVE_HOST_HTTP_ASSET, provider,
                RuntimeManifest.NATIVE_HOST_HTTP_SHA256, "Native Host HTTP provider");
    }

    /** 返回一次性安装完整 Native Host 依赖闭包的命令。 */
    private String bundledNativeHostInstallCommand() {
        String seam = bundledProfileAssetPath(RuntimeManifest.NATIVE_HOST_ASSET);
        String provider = bundledProfileAssetPath(RuntimeManifest.NATIVE_HOST_HTTP_ASSET);
        return "dsh plugin --profile web add " + shellQuote(seam)
                + " " + shellQuote(provider) + " && "
                + "test -f /root/.dsh/profiles/web/node_modules/@deepseek-ai/dsh-native-host/package.json && "
                + "test -f /root/.dsh/profiles/web/node_modules/@deepseek-ai/dsh-native-host-http/package.json";
    }

    /** 覆盖更新后按版本补齐新增的 Native Host 包，已有正确版本时不运行包管理器。 */
    private void ensureBundledNativeHost() throws Exception {
        stageBundledNativeHostPatch();
        removeStaleNativeHostPackages();
        boolean packagesReady = bundledNativeHostPackagesReady();
        boolean assetsReady = bundledNativeHostAssetsReady();
        if (packagesReady && assetsReady) return;
        setProgress("正在补齐 Native Host 运行依赖", 5);
        if (!assetsReady) stageBundledNativeHostPackages();
        if (!packagesReady) {
            runStep("正在迁移 Native Host " + RuntimeManifest.NATIVE_HOST_PACKAGE_VERSION, 10,
                    bundledNativeHostInstallCommand());
        }
    }

    private boolean bundledNativeHostPackagesReady() {
        String version = RuntimeManifest.NATIVE_HOST_PACKAGE_VERSION;
        return profilePackageMatches("@deepseek-ai/dsh-native-host", version)
                && profilePackageMatches("@deepseek-ai/dsh-native-host-http", version);
    }

    private boolean bundledNativeHostAssetsReady() {
        return pinnedProfileAssetMatches(RuntimeManifest.NATIVE_HOST_ASSET,
                RuntimeManifest.NATIVE_HOST_SHA256)
                && pinnedProfileAssetMatches(RuntimeManifest.NATIVE_HOST_HTTP_ASSET,
                RuntimeManifest.NATIVE_HOST_HTTP_SHA256);
    }

    /** Returns whether the bundled Agent RP package matches the APK runtime manifest. */
    private boolean bundledAgentRpReady() {
        return profilePackageMatches("@dsh-external/dsh-agent-rp",
                RuntimeManifest.AGENT_RP_PACKAGE_VERSION);
    }

    /** Returns whether every APK-owned integration artifact is staged in the Web profile. */
    private boolean bundledIntegrationFilesReady() {
        return bundledNativeHostAssetsReady()
                && pinnedProfileAssetMatches(RuntimeManifest.AGENT_RP_ASSET,
                RuntimeManifest.AGENT_RP_SHA256)
                && proot.hasSha256(rootfsFileFromGuest(RuntimeManifest.NATIVE_HOST_PATCH_GUEST),
                RuntimeManifest.NATIVE_HOST_PATCH_SHA256);
    }

    private boolean pinnedProfileAssetMatches(String assetName, String sha256) {
        return proot.hasSha256(rootfsFileFromGuest(bundledProfileAssetPath(assetName)), sha256);
    }

    /** Resolves one absolute rootfs guest path without starting a proot process. */
    private File rootfsFileFromGuest(String guestPath) {
        if (!guestPath.startsWith("/")) {
            throw new IllegalArgumentException("Guest path must be absolute");
        }
        return new File(proot.getRootfsDir(), guestPath.substring(1));
    }

    /** 删除本预览版曾错误加入 profile 的跨版本 Native Host 依赖。 */
    private void removeStaleNativeHostPackages() throws Exception {
        java.util.ArrayList<String> packages = new java.util.ArrayList<>();
        java.util.ArrayList<String> assets = new java.util.ArrayList<>();
        String staleBashEnv = "dsh-bash-env-0.0.1-rc.1.tgz";
        String staleConsumer = "dsh-native-host-bash-env-0.0.1-rc.1.tgz";
        String staleRc7Consumer = "dsh-mobile-native-host-shell-env-rc7-0.1.0-rc.7.1.tgz";
        if (profileDependencyMatches("@deepseek-ai/dsh-bash-env",
                "file:" + bundledProfileAssetPath(staleBashEnv))) {
            packages.add("@deepseek-ai/dsh-bash-env");
            assets.add(bundledProfileAssetPath(staleBashEnv));
        }
        if (profileDependencyMatches("@deepseek-ai/dsh-native-host-bash-env",
                "file:" + bundledProfileAssetPath(staleConsumer))) {
            packages.add("@deepseek-ai/dsh-native-host-bash-env");
            assets.add(bundledProfileAssetPath(staleConsumer));
        }
        if (profileDependencyMatches("@dsh-mobile/native-host-shell-env-rc7",
                "file:" + bundledProfileAssetPath(staleRc7Consumer))) {
            packages.add("@dsh-mobile/native-host-shell-env-rc7");
            assets.add(bundledProfileAssetPath(staleRc7Consumer));
        }
        if (packages.isEmpty()) return;
        StringBuilder command = new StringBuilder("dsh plugin --profile web remove");
        for (String packageName : packages) command.append(' ').append(shellQuote(packageName));
        command.append(" && rm -f");
        for (String asset : assets) command.append(' ').append(shellQuote(asset));
        runStep("清理不匹配当前 DSH 的 Native Host 依赖", 4, command.toString());
    }

    private boolean profileDependencyMatches(String packageName, String expectedSpec) {
        File manifest = new File(proot.getRootfsDir(), "root/.dsh/profiles/web/package.json");
        org.json.JSONObject profile = readJsonManifest(manifest);
        org.json.JSONObject dependencies = profile == null ? null : profile.optJSONObject("dependencies");
        return dependencies != null && expectedSpec.equals(dependencies.optString(packageName));
    }

    /** 检查 Web profile 中包清单的精确版本。 */
    private boolean profilePackageMatches(String packageName, String expectedVersion) {
        File manifest = new File(proot.getRootfsDir(),
                "root/.dsh/profiles/web/node_modules/" + packageName + "/package.json");
        org.json.JSONObject packageManifest = readJsonManifest(manifest);
        return packageManifest != null && expectedVersion.equals(packageManifest.optString("version"));
    }

    private org.json.JSONObject readJsonManifest(File manifest) {
        if (!manifest.isFile()) return null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(manifest), StandardCharsets.UTF_8))) {
            StringBuilder json = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) json.append(line);
            return new org.json.JSONObject(json.toString());
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 把当前 APK 固定的组合 patch 同步到 DSH Web profile。 */
    private void stageBundledNativeHostPatch() throws Exception {
        stagePinnedAsset(RuntimeManifest.NATIVE_HOST_PATCH_ASSET,
                RuntimeManifest.NATIVE_HOST_PATCH_GUEST,
                RuntimeManifest.NATIVE_HOST_PATCH_SHA256,
                "Native Host composition patch");
    }

    /** 安装与当前 APK 一起签名、并由运行时清单固定摘要的 Agent RP 包。 */
    private void installBundledAgentRp() throws Exception {
        String bundle = bundledProfileAssetPath(RuntimeManifest.AGENT_RP_ASSET);
        stagePinnedAsset(RuntimeManifest.AGENT_RP_ASSET, bundle,
                RuntimeManifest.AGENT_RP_SHA256, "Agent RP");
        runStep("安装 Agent RP " + RuntimeManifest.AGENT_RP_COMMIT.substring(0, 7), 99,
                "dsh plugin --profile web add " + shellQuote(bundle) + " && " +
                "test -f /root/.dsh/profiles/web/node_modules/@dsh-external/dsh-agent-rp/package.json");
    }

    /** Overlay-upgrade migration for the APK-pinned Agent RP package. */
    private void ensureBundledAgentRp() throws Exception {
        if (bundledAgentRpReady()
                && pinnedProfileAssetMatches(RuntimeManifest.AGENT_RP_ASSET,
                RuntimeManifest.AGENT_RP_SHA256)) {
            return;
        }
        setProgress("正在迁移 Agent RP 集成", 12);
        installBundledAgentRp();
    }

    /** 返回包管理清单可长期引用的 profile 私有制品路径。 */
    private static String bundledProfileAssetPath(String assetName) {
        return RuntimeManifest.BUNDLED_PROFILE_ASSET_DIR + "/" + assetName;
    }

    /** 把 APK asset 写入 rootfs 的固定 guest 路径并在安装前校验摘要。 */
    private void stagePinnedAsset(String assetName, String guestPath, String expectedSha256,
                                  String label) throws Exception {
        if (!guestPath.startsWith("/root/")) {
            throw new IllegalArgumentException("Bundled asset path must remain under /root");
        }
        File asset = new File(proot.getRootfsDir(), guestPath.substring(1));
        if (asset.getParentFile() != null) asset.getParentFile().mkdirs();
        try (java.io.InputStream input = appContext.getAssets().open(assetName);
             java.io.FileOutputStream output = new java.io.FileOutputStream(asset)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        if (!proot.hasSha256(asset, expectedSha256)) {
            //noinspection ResultOfMethodCallIgnored
            asset.delete();
            throw new Exception("内置 " + label + " asset 摘要不匹配");
        }
    }

    // ================= 下载源：测速 + 用户自选 =================

    /** 统一下载流程：测速 → 弹窗自选源 → 下载（失败自动 fallback 其他源） */
    private void downloadWithPick(int task, String[] urls, String what, File dest,
                                  int pBase, int pDiv, String expectedSha256) throws Exception {
        setProgress(what + "：测速中…（" + urls.length + " 个源并行测速）", pBase);
        long[] lat = proot.probeAll(urls, 6000);
        setProgress(what + "：请在弹窗中选择下载源", pBase + 1);
        String[] ordered = waitUserPick(task, urls, lat);

        boolean ok = false;
        String lastErr = "";
        for (String url : ordered) {
            try {
                proot.downloadRootfs(url, dest, (down, total) -> {
                    if (total <= 0) {
                        setProgress(what + "…（源未提供大小，请耐心等待）", Math.min(99, pBase + 1));
                    } else {
                        int pct = (int) (down * 100 / total);
                        setProgress(what + " " + fmtBytes(down) + "/" + fmtBytes(total) + "（" + pct + "%）（源：" + hostOf(url) + "）",
                                Math.min(99, pBase + 1 + pct / pDiv));
                    }
                });
                if (!proot.hasSha256(dest, expectedSha256)) {
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                    //noinspection ResultOfMethodCallIgnored
                    new File(dest.getAbsolutePath() + ".done").delete();
                    throw new Exception("SHA-256 校验失败（源：" + hostOf(url) + "）");
                }
                ok = true;
                break;
            } catch (Exception e) {
                lastErr = e.getMessage();
            }
        }
        if (!ok) {
            throw new Exception(what + " 下载失败: " + lastErr
                    + "\n\n可尝试：切换网络 / 开启代理");
        }
    }

    /** IO 线程阻塞等待用户在 UI 弹窗中选择下载源（2 分钟超时后自动选最快） */
    private String[] waitUserPick(int task, String[] urls, long[] lat) throws Exception {
        pendingTask = task;
        pendingUrls = urls;
        pendingLat = lat;
        sourceChoice = -1;
        awaitingSource = true;
        setState("请选择下载源（测速完成）", percent, "", "", true);
        synchronized (sourceLock) {
            long deadline = System.currentTimeMillis() + 120_000;
            while (awaitingSource) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                sourceLock.wait(remain);
            }
        }
        awaitingSource = false;

        // 确定首选：用户选择优先，否则自动选测速最快的
        int first = -1;
        if (sourceChoice >= 0 && sourceChoice < urls.length) {
            first = sourceChoice;
            prefs.edit().putString("src_" + task, urls[sourceChoice]).apply();
        } else {
            for (int i = 0; i < lat.length; i++) {
                if (lat[i] >= 0 && (first < 0 || lat[i] < lat[first])) first = i;
            }
            if (first < 0) first = 0;
        }
        String[] ordered = new String[urls.length];
        ordered[0] = urls[first];
        int k = 1;
        for (int i = 0; i < urls.length; i++) {
            if (i != first) ordered[k++] = urls[i];
        }
        return ordered;
    }

    /** UI 调用：用户已选择（index>=0 选中项；-1 自动选最快） */
    public void onSourceChosen(int index) {
        sourceChoice = index;
        awaitingSource = false;
        synchronized (sourceLock) {
            sourceLock.notifyAll();
        }
    }

    public boolean isAwaitingSourceChoice() { return awaitingSource; }

    /** 待选下载源的展示文案（名称 + 延迟）。 */
    public String[] getPendingSourceLabels() {
        if (pendingUrls == null || pendingLat == null) return new String[0];
        String[] labels = new String[pendingUrls.length];
        for (int i = 0; i < pendingUrls.length; i++) {
            String u = pendingUrls[i];
            long l = pendingLat[i];
            labels[i] = sourceLabel(u) + (l >= 0 ? "   延迟 " + l + "ms" : "   不可用 ✗");
        }
        return labels;
    }

    /** 弹窗默认选中项：上次选择 > 测速最快 */
    public int getPendingDefaultIndex() {
        String saved = pendingUrls != null
                ? prefs.getString("src_" + pendingTask, "") : "";
        for (int i = 0; pendingUrls != null && i < pendingUrls.length; i++) {
            if (pendingUrls[i].equals(saved)) return i;
        }
        int best = 0;
        for (int i = 1; pendingLat != null && i < pendingLat.length; i++) {
            if (pendingLat[i] >= 0 && (pendingLat[best] < 0 || pendingLat[i] < pendingLat[best])) best = i;
        }
        return best;
    }

    private static String sourceLabel(String url) {
        String h = hostOf(url);
        if (h.startsWith("cdn.npmmirror")) return "npmmirror CDN（" + h + "）";
        if (h.contains("npmmirror")) return "npmmirror（" + h + "）";
        if (h.contains("tuna")) return "清华镜像（" + h + "）";
        if (h.contains("aliyun")) return "阿里云镜像（" + h + "）";
        if (h.contains("huaweicloud")) return "华为云镜像（" + h + "）";
        if (h.contains("tencent")) return "腾讯云镜像（" + h + "）";
        if (h.contains("nju.edu")) return "南京大学镜像（" + h + "）";
        if (h.contains("hit.edu")) return "哈工大镜像（" + h + "）";
        if (h.contains("bfsu")) return "北外镜像（" + h + "）";
        if (h.contains("sjtu")) return "上海交大镜像（" + h + "）";
        if (h.contains("nodejs.org")) return "Node 官方（" + h + "）";
        if (h.contains("cdimage")) return "Ubuntu 官方（" + h + "）";
        if (h.contains("catbox")) return "catbox 网盘（" + h + "）";
        return h;
    }

    /**
     * 执行单个安装步骤：输出重定向到日志文件（避免大量输出走 proot 管道导致崩溃），
     * 失败时输出日志尾部以便定位。
     */
    private void runStep(String stage, int percent, String cmd) throws Exception {
        setProgress(stage, percent);
        String fullCmd = "(" + cmd + ") >/root/dsh-step.log 2>&1"
                + " || { echo '--- 日志尾部 ---'; tail -100 /root/dsh-step.log; exit 1; }";
        proot.execChecked(fullCmd);
    }

    // ================= 脚本与命令 =================
    public String readAsset(String name) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                appContext.getAssets().open(name), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 返回不含凭据的 Web UI 启动命令；敏感配置只通过 ProcessBuilder 环境传入。 */
    public String startWebCommand() {
        return legacyRuntimeCleanupCommand()
                + "mkdir -p /root/.codex/pets /root/.dsh/plugins 2>/dev/null; "
                + runCoreCommand();
    }

    /**
     * 删除旧版启动器写入 rootfs 的明文凭据和独立监督脚本。
     *
     * <p>安装步骤和每次真实启动都执行，确保从旧版直接升级的用户无需手动重装步骤 ⑥。</p>
     */
    private String legacyRuntimeCleanupCommand() {
        String legacyEnv = shellQuote("/root/" + getWorkdir() + "/.env");
        return "rm -rf /root/dsh-bin /root/dsh-guard.sh /root/dsh-confirm.sh; "
                + "rm -f /root/dsh-watchdog.sh /root/dsh-web-restart.sh /root/dsh-cmd.txt "
                + "/root/dsh-watchdog.log /root/dsh-watchdog-restart.log "
                + legacyEnv + "; ";
    }

    /** Quotes one shell argument for the rootfs bash process. */
    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /** WebUI 实际启动命令核心，始终显式监听 loopback。 */
    private String runCoreCommand() {
        int port = parsePort();
        String opts = " --patch " + shellQuote(RuntimeManifest.NATIVE_HOST_PATCH_GUEST)
                + " --host 127.0.0.1";
        if (port != 3080) opts += " --port " + port;
        return "if command -v dsh >/dev/null 2>&1 && test -f \"$(command -v dsh)\"; then "
                + "exec dsh web" + opts + " > ~/dsh-web.log 2>&1; "
                + "else echo '[DSHA] 固定版本 Agent Host 不可用，请到分步安装页重装 ⑤ Agent Host'; exit 1; fi";
    }

    private String statusCommand() {
        return "curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:" + getPort() + "/ 2>/dev/null || echo 000";
    }

    private String stopWebCommand() {
        return "pkill -f 'bin.js web' 2>/dev/null; pkill -f 'dsh web' 2>/dev/null; echo stopped";
    }

    // ================= 启动 / 停止 =================
    public void startWeb() {
        if (RuntimeMode.isExternalDev()) {
            StartupReadiness readiness = captureStartupReadiness();
            setState("", readiness.isReady() ? 100 : 0, readiness.describe(), "", false);
            return;
        }
        if (BuildConfig.MOCK_RUNTIME) {
            NativeHostServer host = null;
            try {
                host = startNativeHost();
                mockWeb.start(parsePort());
                setState("", 100, "Mock Web UI: http://127.0.0.1:" + getPort(), "", false);
            } catch (IOException e) {
                if (host != null) stopNativeHost(host);
                setState("", 0, "", errMsg("Mock Web UI 启动失败：", e), false);
            }
            return;
        }
        if (webProcess != null && webProcess.isAlive()) {
            return; // 已在运行，避免重复启动
        }
        long generation = webGeneration.incrementAndGet();
        WEB_IO.execute(() -> {
            NativeHostServer host = null;
            try {
                setProgress("正在启动 Web UI", 0);
                proot.ensureRuntimeFiles();
                ensureBundledNativeHost();
                ensureBundledAgentRp();
                host = startNativeHost();
                if (webGeneration.get() != generation) return;
                Process process = proot.execRootfs(startWebCommand(), webEnvironment(host));
                if (webGeneration.get() != generation) {
                    process.destroy();
                    return;
                }
                webProcess = process;
                String out = proot.drainOutput(process);
                if (out == null || out.trim().isEmpty()) {
                    out = proot.execAndRead(
                            "awk 'NR>=1 && /Error: dsh:/{f=1} f{print; n++} f && n>45{exit}' ~/dsh-web.log | head -45; " +
                            "echo '[--- 日志头部---]'; head -3 ~/dsh-web.log 2>/dev/null; " +
                            "echo '[--- 日志尾部 ---]'; " +
                            "L=$(grep -nm1 'Error: dsh:' ~/dsh-web.log | cut -d: -f1); " +
                            "if [ -n \"$L\" ] && [ \"$L\" -gt 50 ]; then sed -n \"$((L-8)),$((L))p\" ~/dsh-web.log 2>/dev/null; fi; " +
                            "tail -c 500 ~/dsh-web.log 2>/dev/null");
                }
                if (webGeneration.get() != generation) return;
                webProcess = null;
                String tail = out.length() > 600 ? out.substring(out.length() - 600) : out;
                setState("", 0, "", "Web UI 意外退出：\n" + tail, false);
            } catch (Throwable e) {
                if (webGeneration.get() != generation) return;
                webProcess = null;
                setState("", 0, "", errMsg("启动出错：", e), false);
            } finally {
                if (host != null) stopNativeHost(host);
            }
        });
    }

    /** Web UI 配置和只读原生宿主发现端点只存在于受 Android 管理的子进程环境中。 */
    private Map<String, String> webEnvironment(NativeHostServer host) {
        Map<String, String> environment = new HashMap<>();
        environment.put("DEEPSEEK_API_KEY", effectiveApiKey());
        environment.put("DSH_PERMISSION_MODE", getPermissionMode());
        environment.put("DSH_HOME", "/root/.dsh");
        environment.put(NativeHostManifest.ENV_ENDPOINT, host.endpoint());
        return environment;
    }

    private NativeHostServer startNativeHost() throws IOException {
        NativeHostManifest manifest = new NativeHostManifest(
                appContext.getPackageName(),
                getVersionName(),
                BuildConfig.MOCK_RUNTIME ? "mock" : "real",
                RuntimeManifest.DSH_VERSION);
        NativeHostServer server = new NativeHostServer(manifest, this::notifyStateListeners);
        server.start();
        NativeHostServer previous;
        synchronized (nativeHostLock) {
            previous = nativeHost;
            nativeHost = server;
        }
        if (previous != null) previous.stop();
        notifyStateListeners();
        return server;
    }

    private void stopNativeHost(NativeHostServer expected) {
        synchronized (nativeHostLock) {
            if (nativeHost == expected) nativeHost = null;
        }
        expected.stop();
        notifyStateListeners();
    }

    private void stopNativeHost() {
        NativeHostServer server;
        synchronized (nativeHostLock) {
            server = nativeHost;
            nativeHost = null;
        }
        if (server != null) {
            server.stop();
            notifyStateListeners();
        }
    }

    public void stopWeb() {
        if (RuntimeMode.isExternalDev()) {
            setState("", 0, "已关闭手机预览；电脑开发服务保持运行", "", false);
            return;
        }
        if (BuildConfig.MOCK_RUNTIME) {
            mockWeb.stop();
            stopNativeHost();
            setState("", 0, "Mock Web UI 已停止", "", false);
            return;
        }
        webGeneration.incrementAndGet();
        stopNativeHost();
        Process p = webProcess;
        webProcess = null;
        if (p != null) p.destroy();
        IO.execute(() -> {
            try {
                proot.execAndRead(stopWebCommand());
                setState("", 0, "已停止后台服务", "", false);
            } catch (Exception ignored) {
            }
        });
    }

    /** 由 Android 前台服务监督器请求一次完整重启。 */
    public void restartWeb() {
        if (RuntimeMode.isExternalDev()) {
            setState("", 0, "开发版只重连 WebView，不重启电脑或手机运行时", "", false);
            return;
        }
        if (BuildConfig.MOCK_RUNTIME) {
            mockWeb.stop();
            stopNativeHost();
            startWeb();
            return;
        }
        webGeneration.incrementAndGet();
        stopNativeHost();
        Process p = webProcess;
        webProcess = null;
        if (p != null) p.destroy();
        IO.execute(() -> {
            proot.execAndRead(stopWebCommand());
            startWeb();
        });
    }

    public void checkStatus() {
        if (RuntimeMode.isExternalDev()) {
            IO.execute(() -> {
                StartupReadiness readiness = captureStartupReadiness();
                setState("", readiness.isReady() ? 100 : 0, readiness.describe(), "", false);
            });
            return;
        }
        if (BuildConfig.MOCK_RUNTIME) {
            setState("", 0, mockWeb.isRunning() ? "状态码：200 (mock)" : "状态码：000 (mock)", "", false);
            return;
        }
        IO.execute(() -> {
            try {
                proot.ensureRuntimeFiles();
                String out = proot.execAndRead(statusCommand());
                setState("", 0, "状态码：" + out.trim(), "", false);
            } catch (Throwable e) {
                setState("", 0, "", errMsg("检查失败：", e), false);
            }
        });
    }

    /** Result of exporting one sanitized Agent RP startup diagnostic report. */
    public static final class DiagnosticExportResult {
        private final String path;
        private final String report;
        private final String error;

        private DiagnosticExportResult(String path, String report, String error) {
            this.path = path;
            this.report = report;
            this.error = error;
        }

        /** @return visible Downloads path, or an empty string when export failed */
        public String getPath() {
            return path;
        }

        /** @return sanitized report suitable for clipboard fallback */
        public String getReport() {
            return report;
        }

        /** @return export error, or an empty string after success */
        public String getError() {
            return error;
        }

        /** @return whether the report was written to Downloads */
        public boolean isSuccess() {
            return error.isEmpty();
        }
    }

    /** Builds and writes one Agent RP-focused startup report without credentials or app content. */
    public DiagnosticExportResult exportAgentRpDiagnostics() {
        String report;
        try {
            report = buildAgentRpDiagnosticReport();
        } catch (Throwable e) {
            report = "DSHA Agent RP diagnostics\nreport_error="
                    + DiagnosticSanitizer.sanitize(describe(e), getApiKey(), false) + "\n";
        }
        String timestamp = new java.text.SimpleDateFormat(
                "yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date());
        String name = "dsha-agent-rp-diagnostics-" + timestamp + ".txt";
        try {
            String path = writeDiagnosticReportToDownloads(report, name);
            return new DiagnosticExportResult(path, report, "");
        } catch (Throwable e) {
            return new DiagnosticExportResult("", report,
                    DiagnosticSanitizer.sanitize(describe(e), getApiKey(), false));
        }
    }

    /** Builds the sanitized diagnostic report; this method performs slow rootfs checks. */
    private String buildAgentRpDiagnosticReport() {
        StartupReadiness readiness = captureStartupReadiness();
        boolean[] steps = stepDoneSnapshot();
        StringBuilder report = new StringBuilder(24576);
        report.append("DSHA Agent RP startup diagnostics\n")
                .append("generated_at=")
                .append(new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US).format(new java.util.Date()))
                .append("\n\n[app]\n")
                .append("version=").append(getVersionName()).append('\n')
                .append("flavor=").append(BuildConfig.FLAVOR).append('\n')
                .append("package=").append(appContext.getPackageName()).append('\n')
                .append("android=").append(android.os.Build.VERSION.RELEASE)
                .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")\n")
                .append("device=").append(android.os.Build.MANUFACTURER).append(' ')
                .append(android.os.Build.MODEL).append('\n')
                .append("abis=").append(java.util.Arrays.toString(android.os.Build.SUPPORTED_ABIS))
                .append("\n\n[pinned runtime]\n")
                .append("rootfs=").append(RuntimeManifest.ROOTFS_VERSION).append('\n')
                .append("node=").append(RuntimeManifest.NODE_VERSION).append('\n')
                .append("pnpm=").append(RuntimeManifest.PNPM_VERSION).append('\n')
                .append("dsh=").append(RuntimeManifest.DSH_VERSION).append('\n')
                .append("agent_host=").append(RuntimeManifest.AGENT_HOST_RUNNER_VERSION).append('\n')
                .append("agent_rp=").append(RuntimeManifest.AGENT_RP_PACKAGE_VERSION)
                .append(" commit ").append(RuntimeManifest.AGENT_RP_COMMIT.substring(0, 7)).append('\n')
                .append("native_host=").append(RuntimeManifest.NATIVE_HOST_PACKAGE_VERSION).append('\n')
                .append("\n[installation]\n");
        for (int step = STEP_ROOTFS; step <= STEP_RUNTIME; step++) {
            report.append(stepName(step)).append('=')
                    .append(step < steps.length && steps[step] ? "ready" : "missing").append('\n');
        }
        report.append("agent_rp_installed=")
                .append(profilePackageVersion("@dsh-external/dsh-agent-rp")).append('\n')
                .append("native_host_installed=")
                .append(profilePackageVersion("@deepseek-ai/dsh-native-host")).append('\n')
                .append("native_http_installed=")
                .append(profilePackageVersion("@deepseek-ai/dsh-native-host-http")).append('\n')
                .append("\n[startup]\n")
                .append("phase=").append(readiness.getPhase()).append('\n')
                .append("summary=").append(readiness.describe()).append('\n')
                .append("process_alive=").append(readiness.isProcessAlive()).append('\n')
                .append("http_status=").append(readiness.getHttpStatus()).append('\n')
                .append("native_host_running=").append(readiness.isNativeHostRunning()).append('\n')
                .append("native_manifest_reads=").append(readiness.getManifestReadCount()).append('\n')
                .append("last_stage=").append(sanitizeDiagnostic(getLastStage(), false)).append('\n')
                .append("last_error=").append(sanitizeDiagnostic(getLastError(), true)).append('\n')
                .append("\n[web profile dependencies]\n")
                .append(profileDependencySummary())
                .append("\n[rootfs]\n")
                .append(sanitizeDiagnostic(proot.diagnoseRootfs(), false))
                .append("\n\n[dsh-step.log filtered tail]\n")
                .append(readDiagnosticLogTail(rootfsFile("root/dsh-step.log")))
                .append("\n[dsh-web.log filtered tail]\n")
                .append(readDiagnosticLogTail(rootfsFile("root/dsh-web.log")))
                .append("\n[crash.log filtered tail]\n")
                .append(readDiagnosticLogTail(new File(appContext.getFilesDir(), "crash.log")));
        return report.toString();
    }

    private String profilePackageVersion(String packageName) {
        File manifest = rootfsFile("root/.dsh/profiles/web/node_modules/"
                + packageName + "/package.json");
        org.json.JSONObject json = readJsonManifest(manifest);
        return json == null ? "missing" : json.optString("version", "unknown");
    }

    private String profileDependencySummary() {
        org.json.JSONObject profile = readJsonManifest(
                rootfsFile("root/.dsh/profiles/web/package.json"));
        org.json.JSONObject dependencies = profile == null
                ? null : profile.optJSONObject("dependencies");
        if (dependencies == null) return "missing\n";
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        java.util.Iterator<String> iterator = dependencies.keys();
        while (iterator.hasNext()) names.add(iterator.next());
        java.util.Collections.sort(names);
        StringBuilder summary = new StringBuilder();
        for (String name : names) {
            summary.append(name).append('=')
                    .append(sanitizeDiagnostic(dependencies.optString(name, ""), false)).append('\n');
        }
        return summary.toString();
    }

    private String readDiagnosticLogTail(File file) {
        if (!file.isFile() || file.length() == 0) return "(missing)\n";
        try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(file, "r")) {
            long start = Math.max(0, input.length() - 16384);
            input.seek(start);
            byte[] bytes = new byte[(int) (input.length() - start)];
            input.readFully(bytes);
            return sanitizeDiagnostic(new String(bytes, StandardCharsets.UTF_8), true);
        } catch (Exception e) {
            return "(read failed: " + sanitizeDiagnostic(describe(e), false) + ")\n";
        }
    }

    private String sanitizeDiagnostic(String value, boolean omitUserContent) {
        return DiagnosticSanitizer.sanitize(value, getApiKey(), omitUserContent);
    }

    private String writeDiagnosticReportToDownloads(String report, String name) throws IOException {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            throw new IOException("Android 10 以下无法无权限写入 Downloads");
        }
        android.content.ContentValues values = new android.content.ContentValues();
        values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                android.os.Environment.DIRECTORY_DOWNLOADS + "/DSHA");
        android.net.Uri uri = appContext.getContentResolver().insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MediaStore 未创建诊断文件");
        try (java.io.OutputStream output = appContext.getContentResolver().openOutputStream(uri)) {
            if (output == null) throw new IOException("MediaStore 未打开诊断文件");
            output.write(report.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            appContext.getContentResolver().delete(uri, null, null);
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(e);
        }
        return "Downloads/DSHA/" + name;
    }

    // ================= 配置重置 =================

    private File rootfsFile(String rel) {
        return new File(proot.getRootfsDir(), rel);
    }

    /** 重置 DSH 设置文件；保留会话与 Android Keystore 中的 API Key。 */
    public String resetConfig() {
        try {
            File settings = rootfsFile("root/.dsh/settings.yaml");
            if (!settings.isFile()) return "没有可重置的 DSH 设置";
            return settings.delete()
                    ? "DSH 设置已重置；对话记录与 API Key 均已保留"
                    : "重置失败：无法删除 settings.yaml";
        } catch (Exception e) {
            return errMsg("重置失败：", e);
        }
    }

    /** 复制应用私有目录中的普通文件。 */
    private void copyFile(File src, File dst) throws Exception {
        if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
        try (java.io.FileInputStream in = new java.io.FileInputStream(src);
             java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
        }
    }
    // ================= 插件控制器 =================
    /** 已装插件目录候选（out-of-tree 插件经符号链接加载）；均为 rootfs 内绝对路径。
     *  只扫 web profile（dsh plugin --profile web add 的真正安装目录）。
     *  其余（.dsh/node_modules 等）是框架依赖目录，不能当"已装插件"显示。 */
    public static final String[] PLUGIN_DIRS = {
            "/root/.dsh/profiles/web/node_modules",
    };
    private final java.util.Map<String, String[]> repoCache = new java.util.concurrent.ConcurrentHashMap<>();

    private String getVersionName() {
        try {
            return appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.1.0";
        }
    }


    /** 列出已装插件：返回 [名称, 状态(启用/禁用)] 数组（合并所有候选目录，先去重） */
    public String[][] listPlugins() {
        return listPlugins(false);
    }

    /**
     * 已装插件：manifest 的 dsh.profile.bundles（系统插件层）+ 实际声明 dsh 元数据的包（用户实装）。
     * 不把 node_modules 顶层普通依赖（react 等）误当插件；隐藏自带后仅剩用户实装。
     */
    public String[][] listPlugins(boolean hideBuiltin) {
        java.util.Set<String> builtin = hideBuiltin ? readBuiltinSnapshot() : new java.util.HashSet<>();
        try {
            java.util.Set<String> names = new java.util.LinkedHashSet<>();
            names.addAll(readBundles());            // manifest dsh.profile.bundles（系统插件层）
            names.addAll(scanDshDeclaredPlugins()); // package.json 带 dsh 字段的包（用户实装）
            if (hideBuiltin) names.removeAll(builtin);
            names.removeIf(n -> n == null || n.startsWith("."));
            if (names.isEmpty()) return new String[0][];
            java.util.List<String[]> list = new java.util.ArrayList<>();
            for (String n : names) {
                list.add(new String[]{n, isPluginDisabled(n) ? "禁用" : "启用"});
            }
            return list.toArray(new String[0][]);
        } catch (Exception ignored) {
        }
        return new String[0][];
    }

    /** 读 profile package.json 的 dsh.profile.bundles（官方插件层清单） */
    private java.util.Set<String> readBundles() {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        try {
            java.io.File pf = new java.io.File(proot.getRootfsDir(), "root/.dsh/profiles/web/package.json");
            if (!pf.isFile()) return set;
            String txt = new String(java.nio.file.Files.readAllBytes(pf.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            org.json.JSONArray bundles = new org.json.JSONObject(txt)
                    .optJSONObject("dsh").optJSONObject("profile").optJSONArray("bundles");
            if (bundles != null) for (int i = 0; i < bundles.length(); i++) {
                String v = bundles.optString(i, "").trim();
                if (!v.isEmpty()) set.add(v);
            }
        } catch (Throwable ignored) {
        }
        return set;
    }

    /** 扫描所有已装包（node_modules 顶层 + .pnpm），返回 package.json 声明了 dsh 字段的包名（dsh 插件的判定标准） */
    private java.util.Set<String> scanDshDeclaredPlugins() {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        for (String d : PLUGIN_DIRS) {
            java.io.File base = new java.io.File(proot.getRootfsDir(), d.substring(1));
            // 顶层
            java.io.File[] top = base.isDirectory() ? base.listFiles() : null;
            if (top != null) for (java.io.File f : top) {
                String n = f.getName();
                String plain = n.endsWith(".disabled") ? n.substring(0, n.length() - 9) : n;
                if (plain.startsWith(".")) continue;
                if (hasDshField(f)) set.add(plain);
            }
            // .pnpm 虚拟目录
            java.io.File pnpm = new java.io.File(base, ".pnpm");
            java.io.File[] es = pnpm.isDirectory() ? pnpm.listFiles(java.io.File::isDirectory) : null;
            if (es == null) continue;
            for (java.io.File e : es) {
                java.io.File nm = new java.io.File(e, "node_modules");
                java.io.File[] pkgs = nm.isDirectory() ? nm.listFiles() : null;
                if (pkgs == null) continue;
                for (java.io.File p : pkgs) {
                    String n = p.getName();
                    if (n.startsWith(".")) continue;
                    if (hasDshField(p)) set.add(n);
                }
            }
        }
        return set;
    }

    /** 判断包目录的 package.json 是否声明 dsh 元数据（顶层 "dsh" 对象存在） */
    private boolean hasDshField(java.io.File pkgDir) {
        try {
            java.io.File pf = new java.io.File(pkgDir, "package.json");
            if (!pf.isFile() || pf.length() > 300000) return false;
            String txt = new String(java.nio.file.Files.readAllBytes(pf.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            org.json.JSONObject root = new org.json.JSONObject(txt);
            return root.has("dsh");
        } catch (Exception e) {
            return false;
        }
    }

    /** 读 profile package.json 声明：dsh.profile.bundles + dependencies 中插件特征包 */
    private java.util.Set<String> readDeclaredPlugins() {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        try {
            java.io.File pf = new java.io.File(proot.getRootfsDir(), "root/.dsh/profiles/web/package.json");
            if (!pf.isFile()) return set;
            String txt = new String(java.nio.file.Files.readAllBytes(pf.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            org.json.JSONObject root = new org.json.JSONObject(txt);
            // dsh.profile.bundles（官方插件层列表，最权威）
            try {
                org.json.JSONArray bundles = root.optJSONObject("dsh")
                        .optJSONObject("profile").optJSONArray("bundles");
                if (bundles != null) for (int i = 0; i < bundles.length(); i++) {
                    String v = bundles.optString(i, "").trim();
                    if (!v.isEmpty()) set.add(v);
                }
            } catch (Exception ignored) {
            }
            // dependencies 全键（dsh profile 的依赖即插件清单，与 dsh/WebUI 统计口径一致）
            org.json.JSONObject deps = root.optJSONObject("dependencies");
            if (deps != null) {
                java.util.Iterator<String> it = deps.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (k != null && !k.trim().isEmpty()) set.add(k);
                }
            }
        } catch (Throwable ignored) {
        }
        return set;
    }

    /** 扫描 node_modules 顶层实体（目录/文件，排除隐藏项） */
    private java.util.Set<String> scanNodeModulesTop() {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        for (String d : PLUGIN_DIRS) {
            java.io.File dir = new java.io.File(proot.getRootfsDir(), d.substring(1));
            java.io.File[] files = dir.isDirectory() ? dir.listFiles() : null;
            if (files == null) continue;
            for (java.io.File f : files) {
                String n = f.getName();
                if (!n.startsWith(".")) set.add(n);
            }
        }
        return set;
    }

    /** 扫描 .pnpm/ 虚拟目录里的插件包实体（pnpm 把所有包塞这里，App 之前漏掉了） */
    private java.util.Set<String> scanPnpmStore() {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        for (String d : PLUGIN_DIRS) {
            java.io.File pnpm = new java.io.File(proot.getRootfsDir(), d.substring(1) + "/.pnpm");
            if (!pnpm.isDirectory()) continue;
            java.io.File[] entries = pnpm.listFiles();
            if (entries == null) continue;
            for (java.io.File e : entries) {
                if (!e.isDirectory()) continue;
                // 形如 <name>@<ver> 或 @scope+name@<ver>
                java.io.File nm = new java.io.File(e, "node_modules");
                if (!nm.isDirectory()) continue;
                java.io.File[] pkgs = nm.listFiles();
                if (pkgs == null) continue;
                for (java.io.File p : pkgs) {
                    String n = p.getName();
                    if (!n.startsWith(".")) set.add(n);
                }
            }
        }
        return set;
    }

    /** 判断插件当前启用/禁用：存在 <name>.disabled 则禁用（顶层或 .pnpm 内精确匹配） */
    private boolean isPluginDisabled(String name) {
        for (String d : PLUGIN_DIRS) {
            java.io.File base = new java.io.File(proot.getRootfsDir(), d.substring(1));
            if (new java.io.File(base, name + ".disabled").exists()) return true;
            java.io.File pnpm = new java.io.File(base, ".pnpm");
            if (!pnpm.isDirectory()) continue;
            java.io.File[] es = pnpm.listFiles(java.io.File::isDirectory);
            if (es == null) continue;
            for (java.io.File e : es) {
                java.io.File nm = new java.io.File(e, "node_modules");
                if (!nm.isDirectory()) continue;
                if (new java.io.File(nm, name + ".disabled").exists()) return true;
            }
        }
        return false;
    }

    /** 读取内置插件快照（rootfs /root/dsha-builtin.txt，安装时生成）；缺失时用内置兜底名单 */
    private java.util.Set<String> readBuiltinSnapshot() {
        java.util.Set<String> set = null;
        try {
            java.io.File f = new java.io.File(proot.getRootfsDir(), "root/dsha-builtin.txt");
            if (f.isFile()) {
                set = new java.util.HashSet<>();
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8))) {
                    String l;
                    while ((l = br.readLine()) != null) {
                        String t = l.trim();
                        if (!t.isEmpty()) set.add(t);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        // 快照缺失/为空时兜底：profile 已知自带项（确保"隐藏自带"随时可用）
        if (set == null || set.isEmpty()) {
            set = new java.util.HashSet<>(java.util.Arrays.asList(
                    "@deepseek-ai", "@standard-schema", "persona-settings", "ui-scale"));
        }
        return set;
    }

    /** 启用/禁用插件：禁用=从 dependencies+bundles 移除声明并改名；启用=还原（避开引号嵌套：用 heredoc 临时脚本） */
    public boolean togglePlugin(String name, boolean enable) {
        try {
            final String PKG = "/root/.dsh/profiles/web/package.json";
            for (String d : PLUGIN_DIRS) {
                java.io.File dir = new java.io.File(proot.getRootfsDir(), d.substring(1));
                if (!dir.isDirectory()) continue;
                java.io.File on = new java.io.File(dir, name);
                java.io.File off = new java.io.File(dir, name + ".disabled");
                if (enable && off.exists()) {
                    String src = readPluginSrc(name);
                    if (src == null || src.isEmpty() || "null".equals(src)) return false;
                    String safe = src.replace("'", "\\'");
                    String r = proot.execAndRead(
                            toggleScript() +
                            "node /root/dsha-toggle.js '" + PKG + "' '" + name + "' on '" + safe + "' && " +
                            "rm -f /root/dsha-toggle.js && " +
                            "mv '" + d + "/" + name + ".disabled' '" + d + "/" + name + "' && echo OK");
                    return r != null && r.contains("OK");
                } else if (!enable && on.exists()) {
                    String r = proot.execAndRead(
                            toggleScript() +
                            "node /root/dsha-toggle.js '" + PKG + "' '" + name + "' off && " +
                            "rm -f /root/dsha-toggle.js && " +
                            "mv '" + d + "/" + name + "' '" + d + "/" + name + ".disabled' && echo OK");
                    return r != null && r.contains("OK");
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 生成修改 package.json 的临时脚本（heredoc，避免嵌套引号） */
    private String toggleScript() {
        return "cat > /root/dsha-toggle.js <<'EOF'\n" +
                "const fs=require('fs');\n" +
                "const pkg=process.argv[2]||'';const pn=process.argv[3]||'';const mode=process.argv[4]||'off';const src=process.argv[5]||'';\n" +
                "if(!pkg||!pn)process.exit(1);\n" +
                "const p=JSON.parse(fs.readFileSync(pkg,'utf-8'));\n" +
                "if(!p.dependencies)p.dependencies={};\n" +
                "if(mode==='on'){\n" +
                "  p.dependencies[pn]=src;\n" +
                "  if(p.dsh&&p.dsh.profile&&Array.isArray(p.dsh.profile.bundles)&&p.dsh.profile.bundles.indexOf(pn)<0)p.dsh.profile.bundles.push(pn);\n" +
                "}else{\n" +
                "  if(p.dependencies[pn])fs.writeFileSync('/root/.dsh/profiles/web/.dsha-src-'+pn,String(p.dependencies[pn]));\n" +
                "  delete p.dependencies[pn];\n" +
                "  if(p.dsh&&p.dsh.profile&&Array.isArray(p.dsh.profile.bundles))p.dsh.profile.bundles=p.dsh.profile.bundles.filter(function(x){return x!==pn;});\n" +
                "}\n" +
                "fs.writeFileSync(pkg,JSON.stringify(p,null,2));\n" +
                "EOF\n";
    }

    /** 读取曾禁用的插件原安装源（启用时还原到 package.json） */
    private String readPluginSrc(String name) {
        try {
            java.io.File f = new java.io.File(proot.getRootfsDir(), "root/.dsh/profiles/web/.dsha-src-" + name);
            if (!f.isFile()) return "";
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8))) {
                return br.readLine() == null ? "" : br.readLine(); // 补：读一行
            }
        } catch (Exception e) {
            return "";
        }
    }

    /** 导出已启用插件为 tar.gz（Android Download/DSHA 目录，MediaStore）
     *  返回：文件路径=成功 / "NO_PLUGINS"=没有可导出插件 / null=失败 */
    public String exportPlugins() {
        try {
            // rootfs 内中转文件（先打包到 rootfs，再从宿主路径读出来拷贝到 Download）
            java.io.File outHost = new java.io.File(proot.getRootfsDir(), "root/plugins-export.tar.gz");
            final String OUT_GUEST = "/root/plugins-export.tar.gz";
            for (String d : PLUGIN_DIRS) {
                java.io.File dir = new java.io.File(proot.getRootfsDir(), d.substring(1));
                if (!dir.isDirectory()) continue;
                // 有可导出条目才打包（空目录/无启用插件直接跳过）
                String has = proot.execAndRead("cd '" + d + "' && ls 2>/dev/null | grep -v disabled | grep -v '^$' | head -1");
                if (has == null || has.trim().isEmpty()) continue;
                String r = proot.execAndRead(
                        "cd '" + d + "' && " +
                        "tar -czhf '" + OUT_GUEST + "' $(ls | grep -v disabled) 2>&1; echo TAR_EXIT=$?");
                if (r == null || !r.contains("TAR_EXIT=0") || !outHost.isFile()) continue;
                String name = "DSHA-plugins-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date()) + ".tar.gz";
                String path = copyToDownloads(outHost, name);
                if (path != null) return path;
            }
            return "NO_PLUGINS";
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 导入插件包：解压到插件目录（rootfs 内中转） */
    public boolean importPlugins(java.io.File tarGz) {
        try {
            java.io.File tmpHost = new java.io.File(proot.getRootfsDir(), "root/plugins-import.tar.gz");
            copyFile(tarGz, tmpHost);
            final String TMP_GUEST = "/root/plugins-import.tar.gz";
            for (String d : PLUGIN_DIRS) {
                java.io.File dir = new java.io.File(proot.getRootfsDir(), d.substring(1));
                if (!dir.isDirectory()) dir.mkdirs();
                String r = proot.execAndRead(
                        "cd '" + d + "' && tar -xzf '" + TMP_GUEST + "' 2>/dev/null && echo OK");
                if (r != null && r.contains("OK")) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpHost.delete();
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 拉取插件市场快照 JSON（GitHub API 列最新快照 → jsdelivr/raw 下载），返回 JSON 文本 */
    /** 拉取插件市场索引：PLUGINS-ALL.md（jsdelivr 优先，含多镜像）；失败时回退本地缓存 */
    public String fetchMarketIndex() {
        String[] urls = {
                "https://cdn.jsdelivr.net/gh/AdamPlatin123/awesome-dsh-plugins@main/PLUGINS-ALL.md",
                "https://cdn.jsdelivr.net/gh/AdamPlatin123/awesome-dsh-plugins@master/PLUGINS-ALL.md",
                "https://gcore.jsdelivr.net/gh/AdamPlatin123/awesome-dsh-plugins@main/PLUGINS-ALL.md",
                "https://fastly.jsdelivr.net/gh/AdamPlatin123/awesome-dsh-plugins@main/PLUGINS-ALL.md",
                "https://raw.githubusercontent.com/AdamPlatin123/awesome-dsh-plugins/main/PLUGINS-ALL.md",
                "https://ghfast.top/https://raw.githubusercontent.com/AdamPlatin123/awesome-dsh-plugins/main/PLUGINS-ALL.md",
                "https://ghproxy.net/https://raw.githubusercontent.com/AdamPlatin123/awesome-dsh-plugins/main/PLUGINS-ALL.md",
                "https://cdn.jsdelivr.net/gh/AdamPlatin123/awesome-dsh-plugins@main/README.md"
        };
        String cached = readMarketCache(); // 先读缓存备用
        for (String u : urls) {
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("User-Agent", "DSHA/" + getVersionName());
                if (conn.getResponseCode() != 200) {
                    conn.disconnect();
                    continue;
                }
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                    if (sb.length() > 1200000) break;
                }
                conn.disconnect();
                String j = sb.toString();
                // 全量列表包含分类折叠；README 兜底含旧表格。两种都够格解析
                boolean ok = j.indexOf("<summary>") >= 0 && j.indexOf("<b>") >= 0
                        && (j.indexOf("[") >= 0) && j.length() > 8000;
                if (ok) {
                    writeMarketCache(j); // 拉成功即缓存，网络抽风时也能秒开
                    return j;
                }
            } catch (Exception ignored) {
            }
        }
        // 全部源失败：回退本地缓存（离线下仍可浏览上次成功的 1998 条）
        if (cached != null && cached.length() > 8000) return cached;
        return null;
    }

    /** 读市场索引本地缓存（App 私有目录） */
    private String readMarketCache() {
        try {
            java.io.File f = new java.io.File(appContext.getFilesDir(), "market-index.md");
            if (f.isFile() && f.length() > 8000)
                return new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 写市场索引缓存 */
    private void writeMarketCache(String s) {
        try {
            java.io.File f = new java.io.File(appContext.getFilesDir(), "market-index.md");
            f.getParentFile().mkdirs();
            java.nio.file.Files.write(f.toPath(), s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** 解析市场索引（PLUGINS-ALL.md 列表式 / README 旧表格式）为 [name, star, owner, 兼容, 分类, 说明, url] */
    public static java.util.List<String[]> parseMarketTable(String md) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        if (md == null) return out;
        String category = "";
        for (String raw : md.split("\n")) {
            String t = raw.trim();
            // ===== 分类：<summary><b>🎓 技能包（2）</b></summary> =====
            int b1 = t.indexOf("<b>");
            if (b1 >= 0) {
                int b2 = t.indexOf("</b>", b1);
                if (b2 > b1) {
                    String c = t.substring(b1 + 3, b2).trim();
                    c = c.replaceAll("（\\s*\\d+\\s*）$", "").replaceAll("\\(\\s*\\d+\\s*\\)$", "").trim();
                    int k = 0;
                    while (k < c.length()) {
                        int cp = c.codePointAt(k);
                        if (cp > 0x2E80) k += Character.charCount(cp); else break;
                    }
                    category = c.substring(k).trim();
                }
                continue;
            }
            // ===== 条目：列表式  - `[可用]` [name](url) ★12 — desc =====
            if (t.startsWith("- `[")) {
                int c1 = t.indexOf('`'), c2 = t.indexOf('`', c1 + 1);
                if (c1 < 0 || c2 < 0) continue;
                String compat = t.substring(c1 + 1, c2).trim();
                int lb = t.indexOf('[', c2), rb = t.indexOf(']', lb + 1);
                if (lb < 0 || rb < 0) continue;
                String name = t.substring(lb + 1, rb).trim();
                int u1 = t.indexOf('(', rb), u2 = t.indexOf(')', u1 + 1);
                if (u1 < 0 || u2 < 0) continue;
                String url = t.substring(u1 + 1, u2).trim();
                if (!url.startsWith("http")) continue;
                String rest = t.substring(u2 + 1);
                // ★star
                String star = "0";
                int st = rest.indexOf("★");
                if (st >= 0) {
                    String sx = rest.substring(st + 1).trim();
                    int d = 0;
                    while (d < sx.length() && Character.isDigit(sx.charAt(d))) d++;
                    if (d > 0) star = sx.substring(0, d);
                }
                String desc = "";
                int dash = rest.indexOf("—");
                if (dash >= 0) desc = rest.substring(dash + 1).trim();
                String owner = "";
                String uu = url.replace("https://github.com/", "").replace("http://github.com/", "");
                int slash = uu.indexOf('/');
                if (slash > 0) owner = uu.substring(0, slash);
                compat = compat.replace("可用", "✅可用").replace("不兼容", "❌不兼容")
                        .replace("待定", "⏳待定").replace("未测", "⏳未测");
                if (compat.length() > 8) compat = compat.substring(0, 8);
                out.add(new String[]{name, star, owner, compat, category, desc, url});
                continue;
            }
            // ===== 条目：表格式  | [name](url) | 类型 | 兼容 | 说明 |  =====
            if (t.startsWith("| [") && t.contains("](")) {
                String[] cells = t.split("\\|");
                if (cells.length < 5) continue;
                String first = cells[1].trim();
                int lb = first.indexOf('['), rb = first.indexOf("](");
                if (lb < 0 || rb < 0) continue;
                String name = first.substring(lb + 1, rb).trim();
                int u1 = first.indexOf('('), u2 = first.lastIndexOf(')');
                if (u1 < 0 || u2 < 0) continue;
                String url = first.substring(u1 + 1, u2).trim();
                if (!url.startsWith("http")) continue;
                String compat = cells.length > 3 ? cells[3].trim() : "";
                String desc = cells.length > 4 ? cells[4].trim() : "";
                String owner = "";
                String uu = url.replace("https://github.com/", "").replace("http://github.com/", "");
                int slash = uu.indexOf('/');
                if (slash > 0) owner = uu.substring(0, slash);
                compat = compat.replace("✅ 运行级可用", "✅可用").replace("⏳ 未测", "⏳未测")
                        .replace("❌ 运行级不兼容", "❌不兼容").replace("✅", "✅可用");
                if (compat.isEmpty() || compat.equals("插件") || compat.equals("合集")) compat = "⏳未测";
                if (compat.length() > 8) compat = compat.substring(0, 8);
                out.add(new String[]{name, "0", owner, compat, category, desc, url});
            }
        }
        return out;
    }

    /** 拉取单个仓库详情（最近更新/star/作者），GitHub API 单查 + 内存缓存 */
    public String[] fetchRepoInfo(String owner, String repo) {
        if (owner == null || owner.isEmpty() || repo == null || repo.isEmpty()) return null;
        String cacheKey = owner + "/" + repo;
        String[] cached = repoCache.get(cacheKey);
        if (cached != null) return cached;
        String[] urls = {
                "https://api.github.com/repos/" + cacheKey,
                "https://ghfast.top/https://api.github.com/repos/" + cacheKey
        };
        for (String u : urls) {
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("User-Agent", "DSHA/" + getVersionName());
                if (conn.getResponseCode() != 200) {
                    conn.disconnect();
                    continue;
                }
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                String all = "";
                String line;
                while ((line = r.readLine()) != null) {
                    all += line;
                    if (all.length() > 100000) break;
                }
                conn.disconnect();
                org.json.JSONObject j = new org.json.JSONObject(all);
                String pushed = j.optString("pushed_at", "");
                if (pushed.length() > 10) pushed = pushed.substring(0, 10);
                String[] info = new String[]{
                        pushed,
                        String.valueOf(j.optInt("stargazers_count", 0)),
                        j.optJSONObject("owner") == null ? "" : j.optJSONObject("owner").optString("login", ""),
                        j.optString("description", "")
                };
                repoCache.put(cacheKey, info);
                return info;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 从 GitHub 仓库拉取 npm 包名（package.json 的 name 字段），用于安装 */
    public String fetchNpmName(String owner, String repo) {
        if (owner == null || owner.isEmpty() || repo == null || repo.isEmpty()) return null;
        String[] urls = {
                "https://raw.githubusercontent.com/" + owner + "/" + repo + "/main/package.json",
                "https://raw.githubusercontent.com/" + owner + "/" + repo + "/master/package.json",
                "https://ghfast.top/https://raw.githubusercontent.com/" + owner + "/" + repo + "/main/package.json"
        };
        for (String u : urls) {
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("User-Agent", "DSHA/" + getVersionName());
                if (conn.getResponseCode() != 200) {
                    conn.disconnect();
                    continue;
                }
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                String all = "";
                String line;
                while ((line = r.readLine()) != null) {
                    all += line;
                    if (all.length() > 50000) break;
                }
                conn.disconnect();
                org.json.JSONObject j = new org.json.JSONObject(all);
                String name = j.optString("name", "");
                if (!name.isEmpty() && !name.contains("${")) return name;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 卸载插件：先物理清理（Java+系统rm双通道）→ dsh remove → manifest 直改兜底；结果全部回显 */
    public String removePlugin(String pkg) {
        StringBuilder log = new StringBuilder();
        try {
            String esc = pkg.replace("'", "'\\''"); // 防注入
            // 1. 先物理清理（即使后面异常，实体也已删除）
            boolean cleared = physicalRemovePluginRobust(pkg);
            log.append("[DSHA] 实体清理").append(cleared ? "完成 ✅" : "失败（仍存在）⚠️").append("\n");
            // 2. dsh remove + manifest 直改
            String py = "python3 - <<'PY'\n" +
                    "import json,sys\n" +
                    "p='/root/.dsh/profiles/web/package.json'\n" +
                    "try:\n" +
                    " d=json.load(open(p))\n" +
                    " d.get('dependencies',{}).pop('" + esc + "',None)\n" +
                    " b=d.get('dsh',{}).get('profile',{}).get('bundles')\n" +
                    " if b: d['dsh']['profile']['bundles']=[x for x in b if x!='" + esc + "']\n" +
                    " json.dump(d,open(p,'w'),indent=2,ensure_ascii=False)\n" +
                    "except Exception as e:\n" +
                    " print('[DSHA] manifest 修改失败:',e); sys.exit(1)\n" +
                    "print('[DSHA] manifest 已移除: " + esc + "')\n" +
                    "PY";
            String r = proot.execAndRead(
                    "( dsh plugin --profile web remove " + esc + " 2>&1 || " +
                    "echo '[DSHA] dsh remove 未生效，走 manifest 直改' ) ; " +
                    py + "; echo REMOVE_EXIT=$?");
            log.append(r);
        } catch (Exception e) {
            log.append("卸载执行异常: ").append(e.getMessage());
        }
        return log.toString();
    }

    /** 双通道物理清理：Java 递归删 + 系统 rm -rf 兜底；返回是否删干净 */
    private boolean physicalRemovePluginRobust(String pkg) {
        java.io.File nm = new java.io.File(proot.getRootfsDir(), "root/.dsh/profiles/web/node_modules");
        try {
            physicalRemovePlugin(pkg); // Java 递归删（.disabled 与 scoped 容器一并处理）
            // 双保险：系统 rm -rf（Android /system/bin/rm，绕过一切 Java/Proot 层怪问题）
            String[] targets = {pkg, pkg + ".disabled"};
            for (String t : targets) {
                java.io.File f = new java.io.File(nm, t);
                if (f.exists()) {
                    Process p = new ProcessBuilder("/system/bin/rm", "-rf", f.getAbsolutePath())
                            .redirectErrorStream(true).start();
                    p.waitFor();
                }
            }
        } catch (Throwable ignored) {
        }
        return !new java.io.File(nm, pkg).exists()
                && !new java.io.File(nm, pkg + ".disabled").exists();
    }

    /** Java 侧物理清理：删 node_modules 顶层实体(.disabled 变体) + scoped 容器 + .pnpm 模糊匹配 */
    private void physicalRemovePlugin(String pkg) {
        try {
            java.io.File nm = new java.io.File(proot.getRootfsDir(), "root/.dsh/profiles/web/node_modules");
            if (!nm.isDirectory()) return;
            String core = pkg;
            if (pkg.startsWith("@") && pkg.contains("/")) {
                // scoped：先删容器内子包，空容器顺手删
                java.io.File container = new java.io.File(nm, pkg.substring(0, pkg.indexOf('/')));
                String sub = pkg.substring(pkg.indexOf('/') + 1);
                deleteRecursively(new java.io.File(container, sub));
                deleteRecursively(new java.io.File(container, sub + ".disabled"));
                if (container.isDirectory()) {
                    String[] left = container.list();
                    if (left == null || left.length == 0) deleteRecursively(container);
                }
                core = pkg.substring(1).replace("/", "+");
            } else {
                deleteRecursively(new java.io.File(nm, pkg));
                deleteRecursively(new java.io.File(nm, pkg + ".disabled"));
            }
            // .pnpm 模糊匹配（不管版本号变体）
            java.io.File pnpm = new java.io.File(nm, ".pnpm");
            if (pnpm.isDirectory()) {
                java.io.File[] es = pnpm.listFiles(java.io.File::isDirectory);
                if (es != null) for (java.io.File e : es) {
                    String n = e.getName();
                    if (n.equals(core) || n.startsWith(core + "@")) deleteRecursively(e);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 递归删除文件/目录（Java 侧，绕过 bash rm 的环境问题） */
    private void deleteRecursively(java.io.File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            java.io.File[] cs = f.listFiles();
            if (cs != null) for (java.io.File c : cs) deleteRecursively(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** 安装插件：优先源码目录（node bin.js），无源码目录自动回退全局 dsh；依赖自愈前置 */
    public String installPlugin(String pkg) {
        return installPlugin(pkg, null);
    }

    /**
     * 安装插件（带 GitHub 兜底）：先按 pkg 装（npm 名），若 404/找不到包 且给了 fallbackSpec，
     * 自动用 github:owner/repo 重试一次（市场条目多为仅 GitHub 发布的仓库插件）。
     */
    public String installPlugin(String pkg, String fallbackSpec) {
        String r = runPluginInstall(pkg);
        if (r != null && fallbackSpec != null && !fallbackSpec.equals(pkg) && isPkgNotFound(r)) {
            r = "\n[自动回退 GitHub 仓库方式安装…]\n" + runPluginInstall(fallbackSpec);
        }
        if (r != null && r.contains("INSTALL_EXIT=0")) {
            return r + "\n\n[已安装到 profile，重启 WebUI 生效]";
        }
        return r == null ? "无输出" : r;
    }

    /** 判定安装输出是否为"包在 registry 找不到"（npm 404 类） */
    private boolean isPkgNotFound(String out) {
        return out.contains("ERR_PNPM_FETCH") || out.contains("not in the npm registry")
                || out.contains("404") || out.contains("ENOTFOUND");
    }

    /** 通过清单固定的全局 DSH 执行一次插件安装。 */
    private String runPluginInstall(String pkg) {
        try {
            return proot.execAndRead(
                    "printf 'registry=https://registry.npmmirror.com\\n' > /root/.npmrc; " +
                    "dsh plugin --profile web add " + pkg + " 2>&1 " +
                    "| tail -15; echo INSTALL_EXIT=${PIPESTATUS[0]}");
        } catch (Exception e) {
            return "安装失败: " + e.getMessage();
        }
    }


    private String copyToDownloads(java.io.File src, String name) {
        // Android 10+ 通过 MediaStore 导出，无需存储权限。旧系统没有无权限写入
        // Downloads 的等价接口，因此明确返回失败，由界面提示用户升级系统。
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return null;
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/gzip");
            cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/DSHA");
            android.net.Uri uri = appContext.getContentResolver().insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri != null) {
                try (java.io.OutputStream os = appContext.getContentResolver().openOutputStream(uri)) {
                    try (java.io.FileInputStream fis = new java.io.FileInputStream(src)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = fis.read(buf)) != -1) os.write(buf, 0, n);
                    }
                }
                return android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS) + "/DSHA/" + name;
            }
        } catch (Exception ignored) {
        }
        return null;
    }
    // ================= 插件控制器结束 =================

}
