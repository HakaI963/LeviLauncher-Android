package org.levimc.launcher.ui.activities;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;

import org.levimc.launcher.R;
import org.levimc.launcher.mcp.McpRequestLog;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpTool;
import org.levimc.launcher.ui.widget.UiKit;

import java.util.List;

/**
 * Settings screen of the in-app MCP server.
 *
 * <p>Shows the live status, endpoint, bearer token, port, LAN switch and the tool list, and lets
 * the user start or stop the listener, rotate the token and copy the connection values. The
 * screen only talks to {@link McpServerManager}; the server itself runs on its own thread.</p>
 */
public class McpSettingsActivity extends BaseActivity implements McpServerManager.Listener {
    private static final int MAX_LOG_ENTRIES = 40;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refresh();
        }
    };

    private McpServerManager manager;
    private TextView statusView;
    private TextView endpointView;
    private TextView tokenView;
    private TextView toolCountView;
    private TextView requestLogView;
    private EditText portInput;
    private SwitchMaterial lanSwitch;
    private MaterialButton startButton;
    private LinearLayout toolsContainer;
    private boolean toolsBuilt;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mcp_settings);
        manager = McpServerManager.get(this);
        logMeasuredWidths();
        bindViews();
        wireActions();
        buildToolList();
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        manager.addStatusListener(this);
        refresh();
    }

    @Override
    protected void onPause() {
        manager.removeStatusListener(this);
        super.onPause();
    }

    /** Called by the manager from its worker thread; UI work is posted to the main thread. */
    @Override
    public void onMcpStateChanged() {
        mainHandler.removeCallbacks(refreshTask);
        mainHandler.post(refreshTask);
    }

    /** Temporary diagnostic: reports which container loses the screen width in portrait. */
    private void logMeasuredWidths() {
        getWindow().getDecorView().post(() -> {
            View scroll = findViewById(R.id.mcp_settings_scroll);
            View root = findViewById(R.id.mcp_settings_root);
            View card = findViewById(R.id.mcp_header);
            View shell = getWindow().getDecorView();
            android.util.Log.i("McpLayout", "screen=" + getResources().getDisplayMetrics().widthPixels
                    + " decor=" + shell.getWidth()
                    + " scroll=" + (scroll == null ? -1 : scroll.getWidth())
                    + " root=" + (root == null ? -1 : root.getWidth())
                    + " card=" + (card == null ? -1 : card.getWidth()));
        });
    }

    private void bindViews() {
        statusView = findViewById(R.id.tv_mcp_status);
        endpointView = findViewById(R.id.tv_mcp_endpoint);
        tokenView = findViewById(R.id.tv_mcp_token);
        toolCountView = findViewById(R.id.tv_mcp_tool_count);
        requestLogView = findViewById(R.id.tv_mcp_request_log);
        portInput = findViewById(R.id.et_mcp_port);
        lanSwitch = findViewById(R.id.switch_mcp_lan);
        startButton = findViewById(R.id.btn_mcp_start);
        toolsContainer = findViewById(R.id.ll_mcp_tools);
        if (startButton != null) UiKit.applyPrimary(startButton);
    }

    private void wireActions() {
        if (startButton != null) {
            startButton.setOnClickListener(v -> {
                manager.setEnabled(!manager.isEnabled());
                mainHandler.postDelayed(refreshTask, 250L);
            });
        }
        MaterialButton rotate = findViewById(R.id.btn_mcp_rotate_token);
        if (rotate != null) rotate.setOnClickListener(v -> {
            manager.rotateBearerToken();
            toast("Bearer token rotated, reconnect your agent");
            refresh();
        });
        MaterialButton copyEndpoint = findViewById(R.id.btn_mcp_copy_endpoint);
        if (copyEndpoint != null) copyEndpoint.setOnClickListener(v -> copy(manager.getEndpointUrl(), "Endpoint copied"));
        MaterialButton copyToken = findViewById(R.id.btn_mcp_copy_token);
        if (copyToken != null) copyToken.setOnClickListener(v -> copy(manager.getBearerToken(), "Token copied"));
        MaterialButton applyPort = findViewById(R.id.btn_mcp_apply_port);
        if (applyPort != null) applyPort.setOnClickListener(v -> applyPort());
        if (portInput != null) {
            portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            portInput.setOnEditorActionListener((view, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    applyPort();
                    return true;
                }
                return false;
            });
        }
        if (lanSwitch != null) {
            lanSwitch.setOnCheckedChangeListener((button, checked) -> {
                if (manager.isLanEnabled() != checked) manager.setLanEnabled(checked);
            });
        }
    }

    private void applyPort() {
        if (portInput == null) return;
        String text = portInput.getText() == null ? "" : portInput.getText().toString().trim();
        int port;
        try {
            port = Integer.parseInt(text);
        } catch (NumberFormatException error) {
            toast("The port must be a number between 1024 and 65535");
            return;
        }
        if (port < 1024 || port > 65535) {
            toast("The port must be between 1024 and 65535");
            return;
        }
        manager.setPort(port);
        toast("Port set to " + manager.getPort());
        refresh();
    }

    private void refresh() {
        if (isFinishing() || isDestroyed()) return;
        if (statusView != null) {
            StringBuilder status = new StringBuilder(manager.isRunning() ? "Running" : "Stopped");
            if (!manager.isEnabled()) status.append(" · disabled");
            String lastError = manager.getLastError();
            if (lastError != null && !lastError.isEmpty()) status.append(" · ").append(lastError);
            statusView.setText(status.toString());
        }
        if (endpointView != null) endpointView.setText(manager.getEndpointUrl());
        if (tokenView != null) tokenView.setText(maskToken(manager.getBearerToken()));
        if (toolCountView != null) {
            toolCountView.setText(manager.listToolNames().size() + " tools");
        }
        if (portInput != null && !portInput.hasFocus()) {
            portInput.setText(String.valueOf(manager.getPort()));
        }
        if (lanSwitch != null && lanSwitch.isChecked() != manager.isLanEnabled()) {
            lanSwitch.setChecked(manager.isLanEnabled());
        }
        if (startButton != null) {
            startButton.setText(manager.isEnabled() ? "Stop server" : "Start server");
        }
        if (requestLogView != null) requestLogView.setText(recentRequests());
    }

    private String maskToken(String token) {
        if (token == null || token.length() < 12) return "…";
        return token.substring(0, 6) + "…" + token.substring(token.length() - 4);
    }

    private String recentRequests() {
        List<McpRequestLog.Entry> entries = manager.getRequestLog().recent(MAX_LOG_ENTRIES);
        if (entries.isEmpty()) return "No requests yet.";
        StringBuilder builder = new StringBuilder();
        for (McpRequestLog.Entry entry : entries) {
            builder.append(entry.format()).append('\n');
        }
        return builder.toString().trim();
    }

    private void buildToolList() {
        if (toolsBuilt || toolsContainer == null) return;
        toolsBuilt = true;
        List<McpTool> tools = manager.registry().tools();
        for (McpTool tool : tools) {
            TextView name = new TextView(this);
            name.setText(tool.name());
            name.setTextSize(13f);
            name.setTypeface(name.getTypeface(), android.graphics.Typeface.BOLD);
            name.setTextColor(UiKit.color(this, R.color.text_primary));
            toolsContainer.addView(name, rowParams(10f));

            TextView description = new TextView(this);
            description.setText(tool.description());
            description.setTextSize(11f);
            description.setTextColor(UiKit.secondaryText(this));
            toolsContainer.addView(description, rowParams(1f));
        }
    }

    private LinearLayout.LayoutParams rowParams(float topMarginDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = Math.round(UiKit.dp(this, topMarginDp));
        return params;
    }

    private void copy(String value, String message) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) {
            toast("The clipboard is not available");
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("LeviLauncher MCP", value));
        toast(message);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
