package com.zxt.dlna.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.zxt.dlna.activity.SettingActivity;
import com.zxt.dlna.dmp.AirPlayService;

/**
 * 开机自启：电视重启后不需要手动打开 App，接收端服务自动常驻，
 * 手机端可以立刻发现设备并投屏。
 *
 * DLNA/UPnP 由 BaseApplication.onCreate 里的 initCling 自动注册，
 * 这里只需要把 AirPlay 前台服务拉起来（进程随 Receiver 启动）。
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    private static final String ACTION_QUICKBOOT =
            "android.intent.action.QUICKBOOT_POWERON";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !ACTION_QUICKBOOT.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            return;
        }
        try {
            if (SettingActivity.getAirPlayOn(context)) {
                context.startService(new Intent(context, AirPlayService.class)
                        .setAction(AirPlayService.ACTION_START));
                Log.i(TAG, "boot completed → AirPlayService start requested");
            } else {
                Log.i(TAG, "boot completed → AirPlay disabled in settings, skip");
            }
        } catch (Throwable t) {
            Log.e(TAG, "boot start failed", t);
        }
    }
}
