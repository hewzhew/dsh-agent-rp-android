package com.deepseekharness.app;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

/** 配置模块：API key / 端口 / 模型 / 沙箱模式 */
public class ConfigFragment extends Fragment {

    private HarnessController c;
    private EditText apiKeyEdit, portEdit, modelEdit;
    private Spinner modeSpinner;
    private CheckBox desktopModeCb;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_config, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        c = HarnessController.get(requireContext());
        apiKeyEdit = view.findViewById(R.id.config_api_key);
        portEdit = view.findViewById(R.id.config_port);
        modelEdit = view.findViewById(R.id.config_model);
        modeSpinner = view.findViewById(R.id.config_mode);
        desktopModeCb = view.findViewById(R.id.config_desktop_mode);
        Button saveBtn = view.findViewById(R.id.config_save);
        TextView repoLink = view.findViewById(R.id.config_repo_link);
        TextView pluginsEntry = view.findViewById(R.id.config_plugins_entry);
        pluginsEntry.setOnClickListener(v ->
                requireActivity().getSupportFragmentManager().beginTransaction()
                        .replace(R.id.fragment_container, new PluginFragment())
                        .addToBackStack("plugins")
                        .commit());

        String[] modes = {"workspace-write", "read-only"};
        ArrayAdapter<String> adapter = new ArrayAdapter<>(requireContext(),
                android.R.layout.simple_spinner_dropdown_item, modes);
        modeSpinner.setAdapter(adapter);

        loadConfig();

        saveBtn.setOnClickListener(v -> {
            String enteredApiKey = apiKeyEdit.getText().toString().trim();
            if (!enteredApiKey.isEmpty()) c.setApiKey(enteredApiKey);
            c.setPort(portEdit.getText().toString().trim());
            c.setModel(modelEdit.getText().toString().trim());
            c.setPermissionMode((String) modeSpinner.getSelectedItem());
            requireContext().getSharedPreferences("deepseekharness", android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("desktop_mode", desktopModeCb.isChecked()).apply();
            apiKeyEdit.setText("");
            apiKeyEdit.setHint(c.hasApiKey() ? "已安全保存；留空保持不变" : "sk-...");
            Toast.makeText(requireContext(), "配置已保存", Toast.LENGTH_SHORT).show();
        });

        // 关于入口：点版本号弹「关于」对话框（GitHub / QQ 群）
        // 版本号动态显示（与应用信息一致）
        try {
            String v = requireContext().getPackageManager()
                    .getPackageInfo(requireContext().getPackageName(), 0).versionName;
            repoLink.setText("DSHA v" + v);
        } catch (Exception ignored) {
        }
        repoLink.setOnClickListener(v -> AboutDialog.show(requireContext()));
    }

    private void loadConfig() {
        apiKeyEdit.setText("");
        apiKeyEdit.setHint(c.hasApiKey() ? "已安全保存；留空保持不变" : "sk-...");
        portEdit.setText(c.getPort());
        modelEdit.setText(c.getModel());
        String mode = c.getPermissionMode();
        int idx = "read-only".equals(mode) ? 1 : 0;
        modeSpinner.setSelection(idx);
        desktopModeCb.setChecked(requireContext()
                .getSharedPreferences("deepseekharness", android.content.Context.MODE_PRIVATE)
                .getBoolean("desktop_mode", false));
    }
}
