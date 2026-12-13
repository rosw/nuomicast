package com.zxt.dlna.activity;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.preference.PreferenceManager;
import android.text.InputType;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.zxt.dlna.R;
import com.zxt.dlna.application.BaseApplication;
import com.zxt.dlna.player.PlayerEngineFactory;

public class IndexActivity extends AppCompatActivity {

    // ========== 兼容旧 Activity 引用 —— 现在不走 Tab 了，这些是空操作 ==========
    @Deprecated
    public static final android.widget.TabHost mTabHost = null;

    @Deprecated
    public static void setSelect() {
        // no-op: Control Tab removed
    }

    private static final String TAG = "IndexActivity";

    private TextView mTvPlayerName;
    private TextView mTvNetworkStatus;
    private TextView mTvServiceStatus;
    private Button mBtnRename;
    private Button mBtnEngine;
    private Button mBtnLogs;

    // 引擎选项（顺序就是 fallback 链）
    private static final String[] ENGINE_LABELS = {
            "自动选择（按协议）",
            "ExoPlayer（HLS/DASH 首选）",
            "IjkPlayer（全格式软解）",
            "系统播放器（MediaPlayer 兜底）"
    };
    private static final String[] ENGINE_VALUES = {
            "",                                             // 空 = 自动
            PlayerEngineFactory.ENGINE_EXOPLAYER,
            PlayerEngineFactory.ENGINE_IJKPLAYER,
            PlayerEngineFactory.ENGINE_NATIVE
    };
    private int currentEngineIndex = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.index);

        mTvPlayerName = findViewById(R.id.tv_player_name);
        mTvNetworkStatus = findViewById(R.id.tv_network_status);
        mTvServiceStatus = findViewById(R.id.tv_service_status);
        mBtnRename = findViewById(R.id.btn_rename);
        mBtnEngine = findViewById(R.id.btn_engine);
        mBtnLogs = findViewById(R.id.btn_logs);

        mBtnRename.setOnClickListener(v -> showRenameDialog());
        mBtnEngine.setOnClickListener(v -> showEngineDialog());
        mBtnLogs.setOnClickListener(v -> {
            Intent intent = new Intent(this, LogViewerActivity.class);
            startActivity(intent);
        });

        // 读取上次保存的引擎偏好
        String saved = PreferenceManager.getDefaultSharedPreferences(this)
                .getString("player_engine_pref", "");
        currentEngineIndex = findEngineIndex(saved);

        // 首次刷新
        refreshDisplay();

        // 给第一个按钮初始焦点 —— 遥控器进来直接看到高亮
        mBtnRename.requestFocus();
    }

    private static int findEngineIndex(String value) {
        for (int i = 0; i < ENGINE_VALUES.length; i++) {
            if (ENGINE_VALUES[i].equals(value)) return i;
        }
        return 0;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshDisplay();
    }

    /**
     * 刷新投屏名称 / IP / 服务状态 / 引擎按钮
     */
    private void refreshDisplay() {
        // 投屏名
        String name = PreferenceManager.getDefaultSharedPreferences(this)
                .getString("player_name", getString(R.string.player_name_local));
        mTvPlayerName.setText(name);

        // IP
        String ip = BaseApplication.getHostAddress();
        if (ip != null && !ip.isEmpty()) {
            mTvNetworkStatus.setText("WiFi: " + ip);
            mTvNetworkStatus.setTextColor(0xff88cc88);
        } else {
            mTvNetworkStatus.setText("WiFi: 未连接");
            mTvNetworkStatus.setTextColor(0xffcc8888);
        }

        // 服务状态
        if (BaseApplication.upnpService != null && BaseApplication.mediaRenderer != null) {
            mTvServiceStatus.setText("✓ 投屏服务运行中");
            mTvServiceStatus.setTextColor(0xff88cc88);
        } else {
            mTvServiceStatus.setText("○ 等待服务启动...");
            mTvServiceStatus.setTextColor(0xffccaa66);
            mHandler.sendEmptyMessageDelayed(MSG_REFRESH, 2000);
        }

        // 引擎按钮文字
        String engineLabel = currentEngineIndex == 0
                ? "引擎: 自动"
                : "引擎: " + ENGINE_LABELS[currentEngineIndex].split("（")[0].trim();
        mBtnEngine.setText(engineLabel);
    }

    private static final int MSG_REFRESH = 1;
    private final Handler mHandler = new Handler() {
        @Override
        public void handleMessage(Message msg) {
            if (msg.what == MSG_REFRESH) refreshDisplay();
        }
    };

    /**
     * 改名对话框 —— 改完自动重启 MediaRenderer
     */
    private void showRenameDialog() {
        String current = PreferenceManager.getDefaultSharedPreferences(this)
                .getString("player_name", getString(R.string.player_name_local));

        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setText(current);
        input.setSelectAllOnFocus(true);

        new AlertDialog.Builder(this)
                .setTitle("修改投屏名称")
                .setView(input)
                .setPositiveButton("确定", (dialog, which) -> {
                    String newName = input.getText().toString().trim();
                    if (newName.isEmpty()) {
                        Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    PreferenceManager.getDefaultSharedPreferences(this)
                            .edit()
                            .putString("player_name", newName)
                            .apply();
                    Log.i(TAG, "投屏名改为: " + newName);

                    // 重启 MediaRenderer 让新名字生效
                    BaseApplication.restartMediaRenderer(this);

                    Toast.makeText(this, "已修改为 \"" + newName + "\"", Toast.LENGTH_SHORT).show();
                    refreshDisplay();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 引擎选择对话框
     */
    private void showEngineDialog() {
        new AlertDialog.Builder(this)
                .setTitle("选择播放引擎")
                .setSingleChoiceItems(ENGINE_LABELS, currentEngineIndex, (dialog, which) -> {
                    currentEngineIndex = which;
                    String value = ENGINE_VALUES[which];
                    PreferenceManager.getDefaultSharedPreferences(this)
                            .edit()
                            .putString("player_engine_pref", value)
                            .apply();
                    Log.i(TAG, "引擎设置改为: " + (value.isEmpty() ? "自动" : value));
                    refreshDisplay();
                    Toast.makeText(this,
                            which == 0 ? "已设为自动选择" : "已设为 " + ENGINE_LABELS[which].split("（")[0].trim(),
                            Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ========== 遥控器兜底 —— 某些 TV ROM AppCompat 自动 Enter 不工作 ==========

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_BUTTON_A) {
            View focus = getCurrentFocus();
            if (focus != null && focus.isClickable()) {
                focus.performClick();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }
}
