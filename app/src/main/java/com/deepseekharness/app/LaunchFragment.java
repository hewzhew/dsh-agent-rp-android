package com.deepseekharness.app;

import android.annotation.SuppressLint;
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
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import java.net.HttpURLConnection;
import java.net.URL;

/** 启动模块：启动/重启/停止 Web UI；启动后自动检测就绪并弹出预览 */
public class LaunchFragment extends Fragment {

    private HarnessController c;
    private WebView webView;
    private FrameLayout previewContainer;
    private TextView statusText, nativeHostStatusText;
    private Button startBtn, restartBtn, stopBtn;
    private LinearLayout controls;
    private boolean fullscreen = false;
    private boolean polling = false;
    private boolean previewBusy = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            exitFullscreen();
        }
    };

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
        });
    }

    /** 允许当前 DSH loopback 端口留在 WebView，其余 HTTPS 地址交给系统浏览器。 */
    private boolean routeTopLevelNavigation(Uri uri) {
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
        if (loopback) return false;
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
        controls = view.findViewById(R.id.launch_controls);

        initPreview();

        c.addStateListener(stateListener);
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCallback);

        startBtn.setOnClickListener(v -> {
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
            if (!c.isHarnessInstalled()) {
                Toast.makeText(requireContext(), "请先完成安装", Toast.LENGTH_LONG).show();
                return;
            }
            exitFullscreen();
            statusText.setText("正在重启 Web UI…");
            Intent stop = new Intent(requireContext(), HarnessService.class)
                    .setAction(HarnessService.ACTION_STOP);
            requireContext().startService(stop);
            // 稍等进程退出，再重新拉起
            mainHandler.postDelayed(() -> {
                Intent i = new Intent(requireContext(), HarnessService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    requireContext().startForegroundService(i);
                } else {
                    requireContext().startService(i);
                }
                statusText.setText("正在重启 Web UI，检测到就绪后自动打开预览…");
                pollWebReady();
            }, 1500);
        });

        stopBtn.setOnClickListener(v -> {
            Intent i = new Intent(requireContext(), HarnessService.class)
                    .setAction(HarnessService.ACTION_STOP);
            requireContext().startService(i);
            exitFullscreen();
            statusText.setText("已发送停止命令");
        });

        // 切模块回来：如果 Web 还在跑，自动恢复全屏预览
        if (c.isWebRunning()) {
            webView.post(this::openPreview);
        } else if (c.isHarnessInstalled()) {
            statusText.setText("点击「启动」运行 Web UI。");
        } else {
            statusText.setText("提示：先到「安装」页完成安装，再回到这里启动。");
        }
        refreshNativeHostStatus();
    }

    /** 轮询检测 WebUI 就绪（HTTP 200），就绪后自动打开预览 */
    private void pollWebReady() {
        if (polling) return;
        polling = true;
        final String url = "http://127.0.0.1:" + c.getPort() + "/";
        new Thread(() -> {
            boolean ok = false;
            for (int i = 0; i < 180; i++) { // 最多约 6 分钟（首次 DSH 启动较慢）
                if (!c.isWebRunning() && !ok) {
                    // 服务进程都没了就别等了（除非刚启动拉起中），放宽到 80 秒后才判死
                    if (i > 40) break;
                }
                if (httpOk(url)) {
                    ok = true;
                    break;
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    break;
                }
            }
            polling = false;
            if (ok && isAdded()) {
                mainHandler.post(this::openPreview);
            } else if (isAdded()) {
                mainHandler.post(() ->
                        statusText.setText("等待 Web UI 就绪超时，可点「重启」再试，或检查日志"));
            }
        }).start();
    }

    private boolean httpOk(String url) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            int code = conn.getResponseCode();
            conn.disconnect();
            return code >= 200 && code < 500;
        } catch (Exception e) {
            return false;
        }
    }

    private void openPreview() {
        // 防重入：openPreview → loadPreview → loadUrl 反复触发（多入口 post 叠加）会递归爆栈
        if (previewBusy) return;
        previewBusy = true;
        try {
            String url = "http://127.0.0.1:" + c.getPort() + "/";
            loadPreview(url);
            enterFullscreen();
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

    private void enterFullscreen() {
        fullscreen = true;
        backCallback.setEnabled(true);
        controls.setVisibility(View.GONE);
        statusText.setVisibility(View.GONE);
        nativeHostStatusText.setVisibility(View.GONE);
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
        backCallback.setEnabled(false);
        controls.setVisibility(View.VISIBLE);
        statusText.setVisibility(View.VISIBLE);
        nativeHostStatusText.setVisibility(View.VISIBLE);
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setBottomNavVisible(true);
        }
    }

    @Override
    public void onDestroyView() {
        if (webView != null) {
            webView.stopLoading();
            webView.setWebViewClient(null);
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
        } else if (c.getMessage() != null && !c.getMessage().isEmpty()) {
            statusText.setText(c.getMessage());
        } else if (c.isBusy()) {
            statusText.setText(c.getStage());
        }
    }

    private void refreshNativeHostStatus() {
        if (nativeHostStatusText != null) {
            nativeHostStatusText.setText(c.getNativeHostStatus());
        }
    }
}
