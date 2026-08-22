package com.deepseekharness.app;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebResourceRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

/** 启动模块：启动/重启/停止 Web UI；启动后自动检测就绪并弹出预览 */
public class LaunchFragment extends Fragment {

    private HarnessController c;
    private WebView webView;
    private FrameLayout previewContainer;
    private TextView statusText, nativeHostStatusText;
    private Button startBtn, restartBtn, stopBtn, diagnosticsBtn;
    private LinearLayout controls;
    private boolean externalDevelopment;
    private boolean fullscreen = false;
    private boolean backDispatchPending = false;
    private volatile boolean polling = false;
    private boolean previewBusy = false;
    private boolean webAppReady = false;
    private boolean sharedAssetOffered = false;
    private Uri pendingSharedUri;
    private String pendingSharedName;
    private String pendingSharedMediaType;
    private ValueCallback<Uri[]> pendingFileChooser;
    private final java.util.concurrent.atomic.AtomicLong pollGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong webReadinessGeneration =
            new java.util.concurrent.atomic.AtomicLong();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final ActivityResultLauncher<Intent> fileChooserLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                ValueCallback<Uri[]> callback = pendingFileChooser;
                pendingFileChooser = null;
                if (callback == null) return;
                callback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(
                        result.getResultCode(), result.getData()));
            });

    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            dispatchLayeredBack();
        }
    };

    /** Let the web surface close its top layer, then use history, then leave immersive preview. */
    private void dispatchLayeredBack() {
        WebView current = webView;
        if (backDispatchPending || current == null) return;
        backDispatchPending = true;
        try {
            current.evaluateJavascript(WebBackBridge.dispatchScript(), result -> {
                backDispatchPending = false;
                if (!isAdded() || !fullscreen || webView != current) return;
                if (WebBackBridge.wasHandled(result)) return;
                if (current.canGoBack()) {
                    current.goBack();
                } else {
                    exitFullscreen();
                }
            });
        } catch (Throwable ignored) {
            backDispatchPending = false;
            if (current.canGoBack()) {
                current.goBack();
            } else {
                exitFullscreen();
            }
        }
    }

    /** 初始化只承载本机 DSH 页面并把外部导航交给系统浏览器的 WebView。 */
    @SuppressLint("SetJavaScriptEnabled")
    private void initPreview() {
        android.content.SharedPreferences prefs = requireContext()
                .getSharedPreferences("deepseekharness", android.content.Context.MODE_PRIVATE);
        boolean desktopMode = prefs.getBoolean("desktop_mode", false);
        previewContainer.removeAllViews();
        webView = new WebView(requireContext());
        setupWebView(webView, desktopMode);
        previewContainer.addView(webView,
                new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void setupWebView(WebView wv, boolean desktopMode) {
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setAllowFileAccessFromFileURLs(false);
        ws.setAllowUniversalAccessFromFileURLs(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        if (desktopMode) {
            wv.getSettings().setUserAgentString("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36");
        }
        boolean debuggable = (requireContext().getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        WebView.setWebContentsDebuggingEnabled(debuggable);
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                return routeTopLevelNavigation(request.getUrl());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return routeTopLevelNavigation(Uri.parse(url));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (view != webView || !isAdded()) return;
                if (isLoopbackNavigation(Uri.parse(url))) {
                    pollWebAppReady(view);
                } else {
                    cancelWebAppReadiness();
                }
            }
        });
        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                cancelPendingFileChooser();
                if (pendingSharedUri != null) {
                    if (SharedAssetPolicy.matchesFileInput(
                            pendingSharedName, pendingSharedMediaType,
                            fileChooserParams.getAcceptTypes())) {
                        Uri selected = pendingSharedUri;
                        clearPendingSharedAsset();
                        filePathCallback.onReceiveValue(new Uri[]{selected});
                    } else {
                        filePathCallback.onReceiveValue(null);
                        Toast.makeText(requireContext(),
                                "这个入口不接收该文件，请选择匹配的角色、预设或世界书导入入口",
                                Toast.LENGTH_LONG).show();
                    }
                    return true;
                }
                pendingFileChooser = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    fileChooserLauncher.launch(intent);
                } catch (ActivityNotFoundException | SecurityException e) {
                    cancelPendingFileChooser();
                    Toast.makeText(requireContext(), "没有可用的系统文件选择器", Toast.LENGTH_SHORT).show();
                }
                return true;
            }
        });
    }

    /** 结束尚未返回的网页文件选择请求，避免 WebView 永久等待回调。 */
    private void cancelPendingFileChooser() {
        ValueCallback<Uri[]> callback = pendingFileChooser;
        pendingFileChooser = null;
        if (callback != null) callback.onReceiveValue(null);
    }

    /** 允许当前 DSH loopback 端口留在 WebView，其余 HTTPS 地址交给系统浏览器。 */
    private boolean isLoopbackNavigation(Uri uri) {
        int configuredPort;
        try {
            configuredPort = Integer.parseInt(c.getPort());
        } catch (NumberFormatException e) {
            configuredPort = 3080;
        }
        String host = uri.getHost();
        boolean loopback = "http".equalsIgnoreCase(uri.getScheme())
                && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))
                && uri.getPort() == configuredPort;
        return loopback;
    }

    /** 允许当前 DSH loopback 端口留在 WebView，其余 HTTPS 地址交给系统浏览器。 */
    private boolean routeTopLevelNavigation(Uri uri) {
        if (isLoopbackNavigation(uri)) return false;
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            Toast.makeText(requireContext(), "已阻止非 HTTPS 外部导航", Toast.LENGTH_SHORT).show();
            return true;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Throwable e) {
            Toast.makeText(requireContext(), "没有可打开该链接的浏览器", Toast.LENGTH_SHORT).show();
        }
        return true;
    }

    /** 加载本机预览 URL。 */
    private void loadPreview(String url) {
        webView.loadUrl(url);
    }

    private final HarnessController.StateListener stateListener = this::refreshFromState;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_launch, container, false);
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        c = HarnessController.get(requireContext());
        previewContainer = view.findViewById(R.id.previewContainer);
        statusText = view.findViewById(R.id.launch_status);
        nativeHostStatusText = view.findViewById(R.id.native_host_status);
        startBtn = view.findViewById(R.id.launch_start);
        restartBtn = view.findViewById(R.id.launch_open);
        stopBtn = view.findViewById(R.id.launch_stop);
        diagnosticsBtn = view.findViewById(R.id.launch_diagnostics);
        controls = view.findViewById(R.id.launch_controls);
        externalDevelopment = RuntimeMode.isExternalDev();
        boolean mockSmoke = BuildConfig.MOCK_RUNTIME
                && MainActivity.ACTION_START_MOCK_SMOKE.equals(requireActivity().getIntent().getAction());

        getParentFragmentManager().setFragmentResultListener(
                MainActivity.NATIVE_SHARE_RESULT, getViewLifecycleOwner(),
                (requestKey, result) -> receiveSharedAsset(result));
        initPreview();

        c.addStateListener(stateListener);
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCallback);

        if (externalDevelopment) {
            startBtn.setText("连接");
            restartBtn.setText("重新加载");
            stopBtn.setText("关闭预览");
            diagnosticsBtn.setVisibility(View.GONE);
        }

        startBtn.setOnClickListener(v -> {
            if (externalDevelopment) {
                statusText.setText("正在连接电脑上的 Agent RP 开发服务…");
                pollWebReady();
                return;
            }
            if (!c.isHarnessInstalled()) {
                Toast.makeText(requireContext(), "请先在「安装」模块完成安装", Toast.LENGTH_LONG).show();
                return;
            }
            // 通过前台服务启动：强保活 + 后台运行（切走不杀）
            Intent i = new Intent(requireContext(), HarnessService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                requireContext().startForegroundService(i);
            } else {
                requireContext().startService(i);
            }
            statusText.setText("正在启动 Web UI，检测到就绪后自动打开预览…");
            pollWebReady();
        });

        restartBtn.setOnClickListener(v -> {
            if (externalDevelopment) {
                cancelReadinessPoll();
                exitFullscreen();
                webView.stopLoading();
                statusText.setText("正在重新连接 Agent RP 开发服务…");
                pollWebReady();
                return;
            }
            if (!c.isHarnessInstalled()) {
                Toast.makeText(requireContext(), "请先完成安装", Toast.LENGTH_LONG).show();
                return;
            }
            cancelReadinessPoll();
            exitFullscreen();
            statusText.setText("正在重启 Web UI…");
            Intent stop = new Intent(requireContext(), HarnessService.class)
                    .setAction(HarnessService.ACTION_STOP);
            requireContext().startService(stop);
            mainHandler.postDelayed(() -> {
                if (!isAdded()) return;
                Intent start = new Intent(requireContext(), HarnessService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    requireContext().startForegroundService(start);
                } else {
                    requireContext().startService(start);
                }
                statusText.setText("正在重启 Web UI，检测到就绪后自动打开预览…");
                pollWebReady();
            }, 1500);
        });

        stopBtn.setOnClickListener(v -> {
            cancelReadinessPoll();
            if (externalDevelopment) {
                webView.stopLoading();
                webView.loadUrl("about:blank");
                exitFullscreen();
                statusText.setText("已关闭预览；电脑上的开发服务没有被停止。");
                return;
            }
            Intent i = new Intent(requireContext(), HarnessService.class)
                    .setAction(HarnessService.ACTION_STOP);
            requireContext().startService(i);
            exitFullscreen();
            statusText.setText("已发送停止命令");
        });

        diagnosticsBtn.setOnClickListener(v -> exportDiagnostics());

        // 切模块回来也重新验证三项就绪条件，不因仅有进程而过早打开页面。
        if (mockSmoke) {
            statusText.setText("正在打开 Mock Web UI…");
            pollWebReady();
        } else if (externalDevelopment) {
            statusText.setText("正在连接真实 Agent RP 开发服务…");
            pollWebReady();
        } else if (c.isWebRunning()) {
            statusText.setText("正在核对 Agent RP 启动状态…");
            pollWebReady();
        } else if (c.isHarnessInstalled()) {
            statusText.setText("点击「启动」运行 Web UI。");
        } else {
            statusText.setText("提示：先到「安装」页完成安装，再回到这里启动。");
        }
        refreshNativeHostStatus();
    }

    /** 轮询 DSH 进程、HTTP 200 与 Native Host 清单读取，全部通过后才打开预览。 */
    private void pollWebReady() {
        long generation = pollGeneration.incrementAndGet();
        polling = true;
        new Thread(() -> {
            StartupReadiness last = externalDevelopment
                    ? StartupReadiness.externalDevelopment(0)
                    : new StartupReadiness(false, 0, false, 0);
            for (int i = 0; i < 180; i++) { // 最多约 6 分钟（首次 DSH 启动较慢）
                if (generation != pollGeneration.get()) return;
                last = c.captureStartupReadiness();
                StartupReadiness update = last;
                mainHandler.post(() -> showReadinessProgress(generation, update));
                if (last.isReady()) break;
                if (!externalDevelopment && !c.getError().isEmpty() && !c.isBusy()) break;
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (generation != pollGeneration.get()) return;
            StartupReadiness result = last;
            mainHandler.post(() -> finishReadinessPoll(generation, result));
        }, "dsha-startup-readiness").start();
    }

    private void showReadinessProgress(long generation, StartupReadiness readiness) {
        if (generation != pollGeneration.get() || !isAdded() || statusText == null) return;
        statusText.setText(readiness.describe());
        refreshNativeHostStatus();
    }

    private void finishReadinessPoll(long generation, StartupReadiness readiness) {
        if (generation != pollGeneration.get() || !isAdded()) return;
        polling = false;
        if (readiness.isReady()) {
            openPreview();
            return;
        }
        String error = c.getError();
        statusText.setText(error == null || error.isEmpty()
                ? "启动尚未就绪：" + readiness.describe()
                + "\n可点「导出启动诊断」直接取得首因，不必反复重启。"
                : error + "\n可点「导出启动诊断」取得完整首因。" );
    }

    private void cancelReadinessPoll() {
        pollGeneration.incrementAndGet();
        polling = false;
    }

    private void exportDiagnostics() {
        diagnosticsBtn.setEnabled(false);
        diagnosticsBtn.setText("正在收集诊断…");
        new Thread(() -> {
            HarnessController.DiagnosticExportResult result = c.exportAgentRpDiagnostics();
            if (!isAdded()) return;
            mainHandler.post(() -> {
                if (!isAdded() || diagnosticsBtn == null) return;
                diagnosticsBtn.setEnabled(true);
                diagnosticsBtn.setText("导出启动诊断");
                if (result.isSuccess()) {
                    Toast.makeText(requireContext(),
                            "诊断已保存到 " + result.getPath(), Toast.LENGTH_LONG).show();
                    statusText.setText("诊断已保存到\n" + result.getPath());
                    return;
                }
                android.content.ClipboardManager clipboard =
                        (android.content.ClipboardManager) requireContext().getSystemService(
                                android.content.Context.CLIPBOARD_SERVICE);
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                        "dsha_agent_rp_diagnostics", result.getReport()));
                Toast.makeText(requireContext(),
                        "写入 Downloads 失败，脱敏诊断已复制", Toast.LENGTH_LONG).show();
                statusText.setText("导出失败：" + result.getError() + "\n脱敏诊断已复制到剪贴板。");
            });
        }, "dsha-diagnostics-export").start();
    }

    private void openPreview() {
        // 防重入：openPreview → loadPreview → loadUrl 反复触发（多入口 post 叠加）会递归爆栈
        if (previewBusy) return;
        previewBusy = true;
        try {
            String url = "http://127.0.0.1:" + c.getPort() + "/";
            cancelWebAppReadiness();
            statusText.setText("Web UI 已就绪，正在装载 Agent RP…");
            loadPreview(url);
        } catch (Throwable t) {
            // 预览闪避：内核异常不拖垮 App
            try {
                statusText.setText("预览加载异常，可点「重启」再试");
            } catch (Throwable ignored) {
            }
        } finally {
            previewBusy = false;
        }
    }

    /** Wait for the actual Agent RP client marker before hiding native startup context. */
    private void pollWebAppReady(WebView current) {
        long generation = webReadinessGeneration.incrementAndGet();
        probeWebAppReady(generation, current, 0);
    }

    private void probeWebAppReady(long generation, WebView current, int attempt) {
        if (generation != webReadinessGeneration.get() || webView != current || !isAdded()) return;
        try {
            current.evaluateJavascript(WebAppReadiness.probeScript(), result -> {
                if (generation != webReadinessGeneration.get() || webView != current || !isAdded()) return;
                WebAppReadiness.Phase phase = WebAppReadiness.parse(result);
                if (phase == WebAppReadiness.Phase.AGENT_RP_READY) {
                    webAppReady = true;
                    statusText.setText(WebAppReadiness.describe(phase));
                    offerPendingSharedAsset(current);
                    enterFullscreen();
                    return;
                }
                statusText.setText(WebAppReadiness.describe(phase));
                if (attempt >= 119) {
                    statusText.setText("Web UI 已打开，但 Agent RP 没有在 30 秒内完成装载。"
                            + "\n可以保留当前页面并导出启动诊断，不必反复重启。");
                    return;
                }
                mainHandler.postDelayed(
                        () -> probeWebAppReady(generation, current, attempt + 1), 250);
            });
        } catch (Throwable ignored) {
            if (attempt >= 119) {
                statusText.setText("无法确认 Agent RP 页面是否完成装载，可尝试重新加载预览。");
                return;
            }
            mainHandler.postDelayed(
                    () -> probeWebAppReady(generation, current, attempt + 1), 250);
        }
    }

    private void cancelWebAppReadiness() {
        webReadinessGeneration.incrementAndGet();
        webAppReady = false;
    }

    private void receiveSharedAsset(Bundle result) {
        Uri uri = result.getParcelable(MainActivity.NATIVE_SHARE_URI);
        String name = result.getString(MainActivity.NATIVE_SHARE_NAME, "shared-roleplay-asset");
        String mediaType = result.getString(MainActivity.NATIVE_SHARE_MEDIA_TYPE, "");
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())
                || !SharedAssetPolicy.supports(name, mediaType)) return;
        pendingSharedUri = uri;
        pendingSharedName = name;
        pendingSharedMediaType = mediaType;
        sharedAssetOffered = false;
        if (webAppReady && webView != null) offerPendingSharedAsset(webView);
    }

    private void offerPendingSharedAsset(WebView current) {
        if (pendingSharedUri == null || sharedAssetOffered || !webAppReady || webView != current) return;
        sharedAssetOffered = true;
        current.evaluateJavascript(WebShareBridge.dispatchScript(
                pendingSharedName == null ? "shared-roleplay-asset" : pendingSharedName,
                pendingSharedMediaType == null ? "" : pendingSharedMediaType), result -> {
            if (!isAdded() || pendingSharedUri == null) return;
            if (WebShareBridge.wasHandled(result)) {
                Toast.makeText(requireContext(),
                        "已接收“" + pendingSharedName + "”，请选择对应的导入入口",
                        Toast.LENGTH_LONG).show();
            } else {
                sharedAssetOffered = false;
                Toast.makeText(requireContext(),
                        "已接收文件，但当前 Agent RP 尚未提供分享入口",
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    private void clearPendingSharedAsset() {
        pendingSharedUri = null;
        pendingSharedName = null;
        pendingSharedMediaType = null;
        sharedAssetOffered = false;
    }

    private void enterFullscreen() {
        fullscreen = true;
        backCallback.setEnabled(true);
        controls.setVisibility(View.GONE);
        statusText.setVisibility(View.GONE);
        nativeHostStatusText.setVisibility(View.GONE);
        diagnosticsBtn.setVisibility(View.GONE);
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setBottomNavVisible(false);
        }
        View decor = getActivity() != null ? getActivity().getWindow().getDecorView() : null;
        if (decor != null) {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    private void exitFullscreen() {
        fullscreen = false;
        backDispatchPending = false;
        backCallback.setEnabled(false);
        controls.setVisibility(View.VISIBLE);
        statusText.setVisibility(View.VISIBLE);
        nativeHostStatusText.setVisibility(View.VISIBLE);
        diagnosticsBtn.setVisibility(externalDevelopment ? View.GONE : View.VISIBLE);
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setBottomNavVisible(true);
        }
    }

    @Override
    public void onDestroyView() {
        cancelReadinessPoll();
        cancelWebAppReadiness();
        cancelPendingFileChooser();
        if (webView != null) {
            webView.stopLoading();
            webView.setWebViewClient(null);
            webView.setWebChromeClient(null);
            webView.destroy();
            webView = null;
        }
        super.onDestroyView();
        if (c != null) c.removeStateListener(stateListener);
        // 退出 Fragment 时恢复底部导航
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setBottomNavVisible(true);
        }
    }

    private void refreshFromState() {
        if (!isAdded()) return;
        refreshNativeHostStatus();
        if (c.getError() != null && !c.getError().isEmpty()) {
            statusText.setText(c.getError());
        } else if (!polling && c.getMessage() != null && !c.getMessage().isEmpty()) {
            statusText.setText(c.getMessage());
        } else if (!polling && c.isBusy()) {
            statusText.setText(c.getStage());
        }
    }

    private void refreshNativeHostStatus() {
        if (nativeHostStatusText != null) {
            nativeHostStatusText.setText(c.getNativeHostStatus());
        }
    }
}
