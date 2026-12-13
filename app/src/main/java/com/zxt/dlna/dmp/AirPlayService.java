package com.zxt.dlna.dmp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import com.zxt.dlna.activity.SettingActivity;
import com.zxt.dlna.dmp.airplay.NetUtils;

/**
 * AirPlayService —— 统一管理所有 AirPlay 子系统
 *
 * ┌─────────────────────────────────────────────────────────────┐
 * │  AirPlayService (前台 Service)                                │
 * │                                                               │
 * │  ├─ AirplayServer native 层 —— RAOP Audio + Mirroring         │
 * │  │   (mDNS: _raop._tcp → native port N)                       │
 * │  │                                                           │
 * │  └─ AirPlayHttpServer (Jetty) —— AirPlay Video HTTP          │
 * │      (mDNS: _airplay._tcp → Jetty port)                      │
 * │                                                               │
 * │  统一设备名 = SettingActivity.getRenderName() (DLNA player_name)│
 * │  用户改一次，DLNA 和 AirPlay 一起重启                           │
 * └─────────────────────────────────────────────────────────────┘
 *
 * 收到 AirPlay Video 指令 → 拉起 GPlayer（Video 模式，PlayerEngine 拉 URL）
 * 收到 Mirroring 指令    → 拉起 GPlayer（Mirroring 模式，RaopServer native 处理）
 */
public class AirPlayService extends Service implements AirPlayHttpServer.AirPlayEventListener {

    private static final String TAG = "AirPlayService";

    public static final String ACTION_AIRPLAY       = "com.zxt.dlna.dmp.AIRPLAY_MIRRORING";
    public static final String ACTION_AIRPLAY_VIDEO = "com.zxt.dlna.dmp.AIRPLAY_VIDEO";
    public static final String ACTION_START         = "com.zxt.dlna.dmp.AirPlayService.START";
    public static final String ACTION_STOP          = "com.zxt.dlna.dmp.AirPlayService.STOP";

    // 当前运行的实例引用 —— 改名时需要重启
    private static AirPlayService mInstance;

    // RaopServer native 层（_raop._tcp mDNS + RAOP 监听）
    private RaopServer mRaopServer;
    // AirPlay Video HTTP Server（_airplay._tcp mDNS）
    private AirPlayHttpServer mHttpServer;

    public static void restart(Context ctx) {
        if (mInstance != null) {
            ctx.startService(new Intent(ctx, AirPlayService.class).setAction(ACTION_STOP));
        }
        ctx.startService(new Intent(ctx, AirPlayService.class).setAction(ACTION_START));
    }

    public static boolean isRunning() { return mInstance != null; }

    @Override
    public void onCreate() {
        super.onCreate();
        mInstance = this;
        startForegroundNotification();
        // ★ 先起 native RAOP 层 → _raop._tcp mDNS 注册 → iOS 屏幕镜像能发现设备
        startNativeRaop();
        // ★ 再起 AirPlay Video HTTP Server → _airplay._tcp mDNS → App 投屏按钮能发现
        startAirPlayVideoHttp();
        Log.i(TAG, "AirPlayService created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        Log.i(TAG, "onStartCommand action=" + action);

        if (ACTION_START.equals(action)) {
            // onCreate 里已经启动了，这里什么也不做
        } else if (ACTION_STOP.equals(action)) {
            stopAirPlay();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "AirPlayService destroyed");
        stopAirPlayVideoHttp();
        stopNativeRaop();
        if (mInstance == this) mInstance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ============ Native RAOP Mirroring Server ============

    private void startNativeRaop() {
        try {
            String deviceName = SettingActivity.getRenderName(this);
            byte[] mac = NetUtils.getLocalMacAddress2();
            mRaopServer = new RaopServer(null);
            boolean ok = mRaopServer.startServer(this, deviceName, mac, 7000,
                    ACTION_AIRPLAY, null);
            Log.i(TAG, "Native RaopServer started=" + ok
                    + ", port=" + mRaopServer.getPort()
                    + ", deviceName=" + deviceName
                    + ", mac=" + NetUtils.bytesToHex(mac));
        } catch (Throwable t) {
            Log.e(TAG, "startNativeRaop FAILED — AirPlay mirroring disabled, app continues", t);
            mRaopServer = null;
        }
    }

    private void stopNativeRaop() {
        if (mRaopServer != null) {
            mRaopServer.stopServer();
            mRaopServer = null;
        }
    }

    // ============ AirPlay Video HTTP Server ============

    private void startAirPlayVideoHttp() {
        String deviceName = SettingActivity.getRenderName(this);
        byte[] mac = NetUtils.getLocalMacAddress2();

        mHttpServer = new AirPlayHttpServer(this, this);
        boolean ok = mHttpServer.start();
        Log.i(TAG, "AirPlay Video HTTP Server started=" + ok
                + ", port=" + mHttpServer.getPort()
                + ", deviceName=" + deviceName
                + ", mac=" + NetUtils.bytesToHex(mac));
    }

    private void stopAirPlayVideoHttp() {
        if (mHttpServer != null) {
            mHttpServer.stop();
            mHttpServer = null;
        }
    }

    // ============ AirPlayHttpServer 回调 ============

    @Override
    public void onPlay(String contentLocation, float startPosition) {
        // AirPlay Video —— 和 DLNA Video 完全同构，PlayerEngine 拉 URL
        Log.i(TAG, "AirPlay Video onPlay: " + contentLocation + ", startPos=" + startPosition);

        // ★ 连接通知
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                android.widget.Toast.makeText(this,
                        "AirPlay 视频已连接",
                        android.widget.Toast.LENGTH_SHORT).show());

        Intent playerIntent = new Intent(this, GPlayer.class);
        playerIntent.setAction(ACTION_AIRPLAY_VIDEO);
        playerIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        playerIntent.putExtra("playURI", contentLocation);
        playerIntent.putExtra("airplay_start_pos", startPosition);
        playerIntent.putExtra("airplay_device_name", SettingActivity.getRenderName(this));
        playerIntent.putExtra("airplay_mac", NetUtils.getLocalMacAddress2());
        startActivity(playerIntent);
    }

    @Override
    public void onRate(float rate) {
        Log.i(TAG, "AirPlay onRate: " + rate);
        // 0 = 暂停，其他 = 播放（iOS 一般发 0 和 1.0）
        // 发给 GPlayer 的 BroadcastReceiver
        Intent i = new Intent("com.zxt.dlna.dmp.AirPlay.RATE");
        i.putExtra("rate", rate);
        sendBroadcast(i);
    }

    @Override
    public void onScrub(double normalizedPosition) {
        Log.i(TAG, "AirPlay onScrub: " + normalizedPosition);
        Intent i = new Intent("com.zxt.dlna.dmp.AirPlay.SCRUB");
        i.putExtra("position", normalizedPosition);
        sendBroadcast(i);
    }

    @Override
    public void onStop() {
        Log.i(TAG, "AirPlay onStop");
        Intent i = new Intent("com.zxt.dlna.dmp.AirPlay.STOP");
        sendBroadcast(i);
    }

    @Override
    public void onReverse() { /* 我们不处理反向事件推送 */ }

    // ============ 私有 ============

    private void stopAirPlay() {
        stopAirPlayVideoHttp();
        stopForeground(true);
        stopSelf();
    }

    private void startForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification notification;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    "airplay_service", "AirPlay Service", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
            notification = new Notification.Builder(this, "airplay_service")
                    .setContentTitle("AirPlay 正在运行")
                    .setContentText("等待设备连接…")
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .build();
        } else {
            notification = new Notification.Builder(this)
                    .setContentTitle("AirPlay 正在运行")
                    .setContentText("等待设备连接…")
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .build();
        }
        startForeground(1, notification);
    }
}
