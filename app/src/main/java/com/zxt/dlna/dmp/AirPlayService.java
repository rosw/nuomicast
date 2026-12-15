package com.zxt.dlna.dmp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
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

    /**
     * 网络变化（断网重连 / 换网 / 有线无线切换）后重新广播服务。
     * 旧的 _raop、_airplay 记录指向旧地址，必须先注销再用新地址注册，
     * 否则手机会一直连到过期地址。
     */
    public static void refreshMdns() {
        final AirPlayService inst = mInstance;
        if (inst == null) return;
        inst.mMdnsHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (inst.mHttpServer != null) {
                        inst.mHttpServer.unregisterAllMdns();
                    }
                    inst.registerAllMdns();
                    Log.i(TAG, "mDNS re-registered after network change, ip="
                            + com.zxt.dlna.application.BaseApplication.getHostAddress());
                } catch (Throwable t) {
                    Log.w(TAG, "refreshMdns failed", t);
                }
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mInstance = this;
        startForegroundNotification();
        // 先起 native RAOP 层 —— 拿到端口（mDNS 注册交给 onStartCommand 统一处理）
        startNativeRaop();
        // 再起 AirPlay Video HTTP Server —— Jetty 自动分配端口
        startAirPlayVideoHttp();
        // ★ 不在这里 registerAllMdns() —— onCreate 和 onStartCommand 会被同一个 Intent 连调
        //   注册统一在 onStartCommand(ACTION_START) 里做，保证只注册一次
        // ★ 也不在这里显示悬浮窗：悬浮窗只属于"开机自启"这条无界面路径，
        //   点图标启动走 UI，两条路径互不干扰
        Log.i(TAG, "AirPlayService created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        Log.i(TAG, "onStartCommand action=" + action);

        if (ACTION_START.equals(action)) {
            // ★ 用户重新开启 AirPlay —— 复用已有的 native RAOP（不重起）
            // 只需要起 Jetty + 重注册 mDNS（如果上次 stop 了的话）
            boolean needStartRaop = (mRaopServer == null || !mRaopServer.isStarted());
            if (needStartRaop) {
                startNativeRaop();
            } else {
                Log.i(TAG, "Reusing existing native RaopServer, skip native start");
            }
            if (mHttpServer == null || !mHttpServer.isRunning()) {
                startAirPlayVideoHttp();
            }
            // ★ 只在 onCreate 没注册过 mDNS 时再注册（防止重复）
            boolean mdnsAlready = (mHttpServer != null && mHttpServer.isRunning());
            // 简化：不判断了——直接先注销再注册，相当于 refresh
            if (mHttpServer != null) mHttpServer.unregisterAllMdns();
            registerAllMdns();
            startForegroundNotification();  // 确保前台通知还在
        } else if (ACTION_STOP.equals(action)) {
            // ★ 用户关闭 AirPlay —— 只停 mDNS 和 Jetty，**不停 native RAOP**
            // 让 native RAOP 留在后台（保持 RTSP 端口监听），只是不再广播 _raop._tcp
            stopAirPlayUserClose();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "AirPlayService destroyed");
        // ★ Service 真被销毁了 → 这次才真 destroy native RAOP
        stopAirPlayVideoHttp();
        stopNativeRaop();  // try-catch 包了，abort trap 不会崩整个应用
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
        if (mRaopServer == null) return;
        try {
            mRaopServer.stopServer();
        } catch (Throwable t) {
            // ★ YUNOS 等定制 ROM 在 DeleteGlobalRef 等 JNI 操作可能 abort trap
            // 兜底：Java 层对象置 null，让 GC 接管后续 native 资源（虽然可能内存泄漏但不会崩）
            Log.w(TAG, "stopNativeRaop JNI abort trap averted — native RAOP may leak but app stays alive", t);
        } finally {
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

    /**
     * ★ Java 层 jmdns 注册 —— 覆盖原生层（依赖 /dev/socket/mdnsd，老电视盒子没这个守护进程）
     * 两个 AirPlay 服务用同一个 JmDNS 实例（同个 UDP 组播 socket），节省资源
     *
     * 注意：
     *  - 必须等 StartActivity.getIp() 把 WiFi IP 写进 BaseApplication 后才能注册
     *  - jmdns.JmDNS.create() 内部调 InetAddress.getHostName() (DNS 反查),
     *    必须在后台线程执行，targetSdk 28 严格模式下主线程网络操作会抛异常
     */
    private void registerAllMdns() {
        if (mHttpServer == null) {
            Log.w(TAG, "mHttpServer is null — skip mDNS register");
            return;
        }
        tryRegisterMdns(0);
    }

    private static final int MAX_MDNS_RETRIES = 15;
    private final Handler mMdnsHandler = new Handler(android.os.Looper.getMainLooper());

    private void tryRegisterMdns(int attempt) {
        String hostAddr = com.zxt.dlna.application.BaseApplication.getHostAddress();
        if (hostAddr == null || hostAddr.isEmpty()) {
            if (attempt < MAX_MDNS_RETRIES) {
                Log.i(TAG, "WiFi IP not ready yet, retry mDNS in 2s (attempt " + (attempt + 1) + "/" + MAX_MDNS_RETRIES + ")");
                mMdnsHandler.postDelayed(() -> tryRegisterMdns(attempt + 1), 2000);
            } else {
                Log.w(TAG, "mDNS register FAILED: WiFi IP never became available after " + MAX_MDNS_RETRIES + " retries");
            }
            return;
        }
        // ★ 丢后台线程 — jmdns 创建有 DNS 反查，主线程 StrictMode 会拦
        final String ip = hostAddr;
        new Thread(() -> {
            try {
                doRegisterMdnsInBackground(ip);
            } catch (Throwable t) {
                Log.e(TAG, "mDNS register crashed in background", t);
            }
        }, "AirPlay-mDNS").start();
    }

    private void doRegisterMdnsInBackground(String ip) {
        Log.i(TAG, "WiFi IP = " + ip + " → start mDNS register (background thread)");
        // ★ 关键：YUNOS netd 防火墙默认拦 UDP 组播入站
        // 必须显式调 setWifiMulticastEnabled(true) 才能放行！
        WifiManager wm = (WifiManager) getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            try {
                java.lang.reflect.Method m = WifiManager.class.getMethod("setWifiMulticastEnabled", boolean.class);
                m.invoke(wm, true);
                Log.i(TAG, "✅ WifiMulticastEnabled = true (via reflection)");
            } catch (Throwable t) {
                Log.w(TAG, "setWifiMulticastEnabled failed", t);
            }
        }
        // ★ 关键：_raop 和 _airplay 必须指向同一个 native 端口。
        // iOS 的 /info、/pair-setup、/pair-verify、/fp-setup 和 RTSP SETUP
        // 都在同一条 TCP 连接上完成，native 侧握手状态是 per-connection 的，
        // 拆到 Jetty 上握手必然失败（症状就是设备能发现但点不动）。
        int nativePort = (mRaopServer != null && mRaopServer.isStarted()) ? mRaopServer.getPort() : 0;
        if (nativePort > 0) {
            mHttpServer.registerRaopMdns(nativePort);
            mHttpServer.registerAirplayMdns(nativePort);
            Log.i(TAG, "mDNS registered: _raop + _airplay → native port " + nativePort);
        } else {
            Log.w(TAG, "RaopServer not started — _raop skipped, _airplay falls back to Jetty (mirroring will fail)");
            if (mHttpServer.isRunning() && mHttpServer.getPort() > 0) {
                mHttpServer.registerAirplayMdns(mHttpServer.getPort());
            }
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

    // ============ 用户开关（只停广播/HTTP，不停 native RAOP 监听） ============

    private void stopAirPlayUserClose() {
        Log.i(TAG, "stopAirPlayUserClose — 停 mDNS + Jetty，native RAOP 保留在后台");
        try {
            if (mHttpServer != null) {
                mHttpServer.unregisterAllMdns();   // 先注销 mDNS
                mHttpServer.stop();                // 再停 Jetty
            }
        } catch (Throwable t) {
            Log.w(TAG, "stopAirPlayUserClose error", t);
        }
        stopForeground(true);
        // ★ 不停 native RAOP — 让它留在后台等下次用户开启
    }

    // ============ 应用真退出（Service.onDestroy 才调） ============

    private void stopAirPlay() {
        stopAirPlayVideoHttp();
        stopNativeRaop();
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
