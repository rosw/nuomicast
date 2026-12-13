package com.zxt.dlna.activity;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.ListView;
import android.widget.SimpleAdapter;
import android.widget.Toast;

import com.zxt.dlna.R;
import com.zxt.dlna.util.SimpleLogger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 调试日志查看页 — 从设置页「调试日志」进入
 * 显示 SimpleLogger 里最近 50 条日志
 */
public class LogViewerActivity extends Activity {

    private ListView mListView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.log_viewer);

        mListView = (ListView) findViewById(R.id.log_list);
        Button btnClear = (Button) findViewById(R.id.btn_clear);
        Button btnBack = (Button) findViewById(R.id.btn_back);

        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SimpleLogger.clear(LogViewerActivity.this);
                refresh();
                Toast.makeText(LogViewerActivity.this, "已清空", Toast.LENGTH_SHORT).show();
            }
        });

        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        refresh();

        // 遥控器焦点：进去直接让 ListView 获得焦点 —— 能 DPAD 滚动日志
        mListView.requestFocus();
    }

    private void refresh() {
        List<String> logs = SimpleLogger.getAll(this);
        List<Map<String, String>> data = new ArrayList<>();
        for (String line : logs) {
            Map<String, String> m = new HashMap<>();
            m.put("line", line);
            data.add(m);
        }
        SimpleAdapter adapter = new SimpleAdapter(this, data,
                android.R.layout.simple_list_item_1,
                new String[]{"line"}, new int[]{android.R.id.text1});
        mListView.setAdapter(adapter);
    }
}
