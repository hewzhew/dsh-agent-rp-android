package com.deepseekharness.app;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;

import com.google.android.material.bottomnavigation.BottomNavigationView;

public class MainActivity extends AppCompatActivity {

    static final String ACTION_START_MOCK_SMOKE =
            "com.deepseekharness.app.action.START_MOCK_SMOKE";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 崩溃捕获：写日志到 files/crash.log，并继续交给系统默认 handler（保留 DropBox 崩溃报告）
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, t) -> {
            try {
                java.io.File f = new java.io.File(getFilesDir(), "crash.log");
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true)) {
                    fos.write(("\n===== " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + " =====\n"
                            + android.util.Log.getStackTraceString(t) + "\n").getBytes());
                }
            } catch (Exception ignored) {
            }
            // 转交系统默认 handler（否则系统 CrashReport/DropBox 收不到，只剩我们自己写的日志）
            if (prev != null) {
                prev.uncaughtException(thread, t);
            } else {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });

        // 首次启动进入引导页
        SharedPreferences prefs = getSharedPreferences("deepseekharness", MODE_PRIVATE);
        if (RuntimeMode.isEmbedded() && !prefs.getBoolean("welcomed", false)) {
            startActivity(new Intent(this, WelcomeActivity.class));
            finish();
            return;
        }

        setContentView(R.layout.activity_main);

        // Instrumentation enters through the exported Activity, then the app
        // itself starts its private Service. Only the mock flavor honors this
        // action; real and development builds ignore it.
        if (BuildConfig.MOCK_RUNTIME
                && ACTION_START_MOCK_SMOKE.equals(getIntent().getAction())) {
            Intent service = new Intent(this, HarnessService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(service);
            } else {
                startService(service);
            }
        }

        // 沉浸式全屏（隐藏状态栏 + 系统导航栏）
        Window window = getWindow();
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        hideSystemUI();

        if (RuntimeMode.isEmbedded()) requestPermissions();

        BottomNavigationView nav = findViewById(R.id.bottom_nav);

        if (RuntimeMode.isExternalDev()) {
            nav.setVisibility(View.GONE);
        }

        if (savedInstanceState == null) {
            if (!RuntimeMode.isEmbedded()) {
                nav.setSelectedItemId(R.id.nav_launch);
                switchFragment(new LaunchFragment());
            } else {
                switchFragment(new InstallFragment());
            }
        }

        nav.setOnItemSelectedListener(item -> {
            int id = item.getItemId();
            Fragment f;
            if (id == R.id.nav_install) {
                f = new InstallFragment();
            } else if (id == R.id.nav_launch) {
                f = new LaunchFragment();
            } else if (id == R.id.nav_config) {
                f = new ConfigFragment();
            } else if (id == R.id.nav_terminal) {
                f = new TerminalFragment();
            } else {
                f = new WorkspaceFragment();
            }
            switchFragment(f);
            return true;
        });
    }

    private void switchFragment(Fragment f) {
        getSupportFragmentManager().beginTransaction()
                .replace(R.id.fragment_container, f)
                .commit();
    }

    /** 显示/隐藏底部导航栏（WebView 全屏时隐藏） */
    public void setBottomNavVisible(boolean visible) {
        BottomNavigationView nav = findViewById(R.id.bottom_nav);
        if (nav != null) {
            nav.setVisibility(visible && !RuntimeMode.isExternalDev() ? View.VISIBLE : View.GONE);
        }
    }

    /** 自动申请所需权限：通知（前台服务需要）+ 电池优化白名单（保活） */
    private void requestPermissions() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        TaskNotifier.appInForeground = true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        TaskNotifier.appInForeground = false;
    }

    private void hideSystemUI() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }
}
