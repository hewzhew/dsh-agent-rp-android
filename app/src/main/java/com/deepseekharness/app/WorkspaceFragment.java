package com.deepseekharness.app;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;

/** Manages the app-private DSH workspace without exposing device shell or plaintext exports. */
public class WorkspaceFragment extends Fragment {

    private HarnessController controller;
    private EditText workdirEdit;
    private TextView infoText;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_workspace, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        controller = HarnessController.get(requireContext());
        workdirEdit = view.findViewById(R.id.workspace_path);
        infoText = view.findViewById(R.id.workspace_info);
        Button applyButton = view.findViewById(R.id.workspace_apply);
        Button clearButton = view.findViewById(R.id.workspace_clear);
        Button resetButton = view.findViewById(R.id.workspace_reset);

        workdirEdit.setText(controller.getWorkdir());
        refreshInfo();

        applyButton.setOnClickListener(v -> {
            String workdir = workdirEdit.getText().toString().trim();
            if (!workdir.matches("[A-Za-z0-9._-]{1,64}")) {
                Toast.makeText(requireContext(),
                        "目录名只能包含字母、数字、点、下划线和短横线",
                        Toast.LENGTH_LONG).show();
                return;
            }
            controller.setWorkdir(workdir);
            refreshInfo();
            Toast.makeText(requireContext(), "工作区已更新", Toast.LENGTH_SHORT).show();
        });

        resetButton.setOnClickListener(v -> new AlertDialog.Builder(requireContext())
                .setTitle("重置 DSH 设置？")
                .setMessage("将删除 settings.yaml；会话和 Android Keystore 中的 API Key 保留。")
                .setPositiveButton("重置", (dialog, which) -> Toast.makeText(
                        requireContext(), controller.resetConfig(), Toast.LENGTH_LONG).show())
                .setNegativeButton("取消", null)
                .show());

        clearButton.setOnClickListener(v -> new AlertDialog.Builder(requireContext())
                .setTitle("清除整个运行环境？")
                .setMessage("这会删除 Ubuntu、DSH、插件和全部本机会话，无法撤销。")
                .setPositiveButton("清除", (dialog, which) -> {
                    controller.getProot().uninstall();
                    refreshInfo();
                    Toast.makeText(requireContext(), "运行环境已清除", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("取消", null)
                .show());
    }

    @Override
    public void onResume() {
        super.onResume();
        if (controller != null) refreshInfo();
    }

    private void refreshInfo() {
        String state = controller.isHarnessInstalled() ? "已安装"
                : controller.getProot().isInstalled() ? "Linux 环境已就绪" : "未安装";
        infoText.setText("环境状态：" + state
                + "\n\n工作区：/root/" + controller.getWorkdir()
                + "\n\n技术验证版不向其他应用暴露私有目录，也不导出含会话或密钥的明文备份。");
    }
}
