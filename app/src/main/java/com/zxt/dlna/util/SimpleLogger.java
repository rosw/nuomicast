package com.zxt.dlna.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.format.DateFormat;
import android.util.Log;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 静默环形日志 —— SharedPreferences 存最近 N 条，覆盖最旧，线程安全
 * 用于播放器错误、引擎切换、DLNA 发现状态等调试信息
 * 不弹窗、不打断投屏体验，用户从设置页 → 调试日志 查看
 */
public class SimpleLogger {
    private static final String PREFS = "nuomi_logs";
    private static final int MAX_ENTRIES = 50;

    public static final int INFO = 0;
    public static final int WARN = 1;
    public static final int ERROR = 2;

    public static synchronized void log(Context ctx, int level, String tag, String msg) {
        try {
            SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            List<String> entries = new ArrayList<>();
            // 先读现有
            for (int i = 0; i < MAX_ENTRIES; i++) {
                String line = sp.getString("e" + i, null);
                if (line != null) entries.add(line);
            }
            // 加新的
            String ts = DateFormat.format("HH:mm:ss", new Date()).toString();
            String levelStr = level == INFO ? "I" : level == WARN ? "W" : "E";
            entries.add(ts + " " + levelStr + " " + tag + ": " + msg);
            // 只保留最后 MAX_ENTRIES 条
            if (entries.size() > MAX_ENTRIES) {
                entries = entries.subList(entries.size() - MAX_ENTRIES, entries.size());
            }
            // 写回
            SharedPreferences.Editor ed = sp.edit().clear();
            for (int i = 0; i < entries.size(); i++) {
                ed.putString("e" + i, entries.get(i));
            }
            ed.apply();
        } catch (Throwable t) {
            Log.e("SimpleLogger", "log failed", t);
        }
    }

    public static synchronized List<String> getAll(Context ctx) {
        List<String> list = new ArrayList<>();
        try {
            SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            for (int i = 0; i < MAX_ENTRIES; i++) {
                String line = sp.getString("e" + i, null);
                if (line != null) list.add(line);
            }
        } catch (Throwable t) {
            Log.e("SimpleLogger", "getAll failed", t);
        }
        return list;
    }

    public static synchronized void clear(Context ctx) {
        try {
            ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().clear().apply();
        } catch (Throwable t) {
            Log.e("SimpleLogger", "clear failed", t);
        }
    }
}
