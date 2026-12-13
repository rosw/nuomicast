package com.zxt.dlna.dmp;

import com.zxt.dlna.activity.SettingActivity;
import com.zxt.dlna.dmp.airplay.NetUtils;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;

/**
 * AirPlayHttpServer —— AirPlay Video HTTP 接收层
 *
 * 和 AirplayServer native 层的区别：
 *   - native 层：只处理 RAOP RTSP（Audio + Mirroring RTP H.264）
 *   - 这里 Java 层：处理 AirPlay Video HTTP 协议（/play /rate /scrub /stop /server-info 等）
 *
 * iPhone 发视频 → POST /play（Content-Location header 带 URL）→ 我们 playerEngine.setDataSource(url)
 * 这个和 DLNA Video 在播放层上完全同构，都是 PlayerEngine 拉 URL。
 *
 * mDNS `_airplay._tcp` 由 native 层注册（raop port + 1），
 * 但那个 port 上的 httpd 只识别 RAOP RTSP，Video 端点全返回 404。
 * 所以我们这里起一个独立的 Jetty Server 监听新端口（默认 7100），
 * 再用 jmdns 覆盖注册 `_airplay._tcp` 指向这个新端口。
 */
public class AirPlayHttpServer {

    private static final String TAG = "AirPlayHttpServer";

    // AirPlay 支持的 features bitfield —— nto.github.io/AirPlay 2.2 节
    private static final int FEATURES =
            (1 << 0)  // Video
          | (1 << 1)  // Photo
          | (1 << 3)  // VideoVolumeControl
          | (1 << 4)  // VideoHTTPLiveStreams —— iPhone 推 m3u8 必需
          | (1 << 5)  // Slideshow
          | (1 << 7)  // Screen Mirroring
          | (1 << 8)  // ScreenRotate
          | (1 << 9); // Audio

    private final Context mContext;
    private Server mJettyServer;
    private int mPort;
    private volatile boolean mRunning;
    private AirPlayEventListener mListener;

    /** 收到 AirPlay Video 指令时回调 */
    public interface AirPlayEventListener {
        void onPlay(String contentLocation, float startPosition);
        void onRate(float rate);
        void onScrub(double normalizedPosition);
        void onStop();
        void onReverse();
    }

    public AirPlayHttpServer(Context context, AirPlayEventListener listener) {
        mContext = context.getApplicationContext();
        mListener = listener;
        // ★ 不传固定端口，让系统自动分配空闲端口 —— 避免 EADDRINUSE
        mPort = 0;
    }

    public int getPort()    { return mPort; }
    public boolean isRunning() { return mRunning; }

    public synchronized boolean start() {
        if (mRunning) return true;
        try {
            // ★ port=0 → 操作系统分配空闲端口，彻底避免 7100 被占
            mJettyServer = new Server(0);
            ServletContextHandler ctx = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
            ctx.setContextPath("/");

            // AirPlay Video / Photos 端点
            ctx.addServlet(new ServletHolder(new AirPlayServlets.ServerInfoServlet(this)),  "/server-info");
            ctx.addServlet(new ServletHolder(new AirPlayServlets.PlayServlet(this)),        "/play");
            ctx.addServlet(new ServletHolder(new AirPlayServlets.RateServlet(this)),        "/rate");
            ctx.addServlet(new ServletHolder(new AirPlayServlets.ScrubServlet(this)),       "/scrub");
            ctx.addServlet(new ServletHolder(new AirPlayServlets.StopServlet(this)),        "/stop");
            ctx.addServlet(new ServletHolder(new AirPlayServlets.ReverseServlet()),         "/reverse");
            ctx.addServlet(new ServletHolder(new AirPlayServlets.PhotoServlet(this)),        "/photo");

            mJettyServer.setHandler(ctx);
            mJettyServer.setStopAtShutdown(true);
            mJettyServer.start();
            mPort = mJettyServer.getConnectors()[0].getLocalPort();

            Log.i(TAG, "AirPlay Video HTTP Server started on port " + mPort);
            mRunning = true;
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            mJettyServer = null;
            return false;
        }
    }

    public synchronized void stop() {
        if (!mRunning) return;
        mRunning = false;
        try {
            unregisterAllMdns();
        } catch (Throwable t) { /* ignore */ }
        try {
            if (mJettyServer != null) {
                mJettyServer.stop();
                mJettyServer = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "stop failed", t);
        }
        Log.i(TAG, "AirPlay Video HTTP Server stopped");
    }

    // ============ 端点回调 ============

    AirPlayEventListener getListener() { return mListener; }
    Context getContext() { return mContext; }
    String getDeviceName() { return SettingActivity.getRenderName(mContext); }
    byte[] getDeviceId()   { return NetUtils.getLocalMacAddress2(); }
    int getFeatures()      { return FEATURES; }

    // ============ mDNS 注册（全部用 jmdns —— 纯 Java UDP 组播，不依赖 Android mdnsd） ============

    private Object mJmdnsInstance;          // 单例 JmDNS —— 注册两个服务共用
    private Object mAirplayServiceInfo;    // _airplay._tcp
    private Object mRaopServiceInfo;        // _raop._tcp

    /** 懒加载 JmDNS 实例（IP 必须等 WiFi 连上后才能拿到） */
    private Object getOrCreateJmdns() throws Exception {
        if (mJmdnsInstance != null) return mJmdnsInstance;
        String hostAddr = com.zxt.dlna.application.BaseApplication.getHostAddress();
        if (hostAddr == null || hostAddr.isEmpty()) {
            throw new IllegalStateException("WiFi IP not ready yet — mDNS deferred");
        }
        // ★ 强制只用 IPv4 — 老电视盒子没有 IPv6 全局地址
        // jmdns 3.5.9 默认同时开 IPv4+IPv6 socket，
        // 但 IPv6 socket 没有可用网络接口时组播包发不出去
        System.setProperty("java.net.preferIPv4Stack", "true");
        Class<?> jmdnsClass = Class.forName("javax.jmdns.JmDNS");
        java.net.InetAddress local = java.net.InetAddress.getByName(hostAddr);
        mJmdnsInstance = jmdnsClass.getMethod("create", java.net.InetAddress.class)
                .invoke(null, local);
        Log.i(TAG, "JmDNS created on IPv4 " + hostAddr + " (preferIPv4Stack=true)");
        return mJmdnsInstance;
    }

    /** ★ 公共：注册 _airplay._tcp，指向 Jetty HTTP 端口 */
    public boolean registerAirplayMdns() {
        try {
            Object jmdns = getOrCreateJmdns();
            Class<?> serviceInfoClass = Class.forName("javax.jmdns.ServiceInfo");
            mAirplayServiceInfo = serviceInfoClass
                    .getMethod("create", String.class, String.class, int.class, int.class, int.class, java.util.Map.class)
                    .invoke(null,
                            "_airplay._tcp.local.",
                            getDeviceName() + "@" + NetUtils.bytesToHex(getDeviceId()).replace(":", ""),
                            mPort,
                            1, 0,
                            buildAirplayTxt());
            jmdns.getClass().getMethod("registerService", serviceInfoClass).invoke(jmdns, mAirplayServiceInfo);
            Log.i(TAG, "mDNS _airplay._tcp registered on port " + mPort);
            return true;
        } catch (ClassNotFoundException e) {
            Log.w(TAG, "jmdns not available — iPhone 只能手动输入 IP");
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "registerAirplayMdns failed", t);
            return false;
        }
    }

    /** ★ 公共：注册 _raop._tcp，指向原生 RAOP RTSP 端口 */
    public boolean registerRaopMdns(int raopPort) {
        try {
            Object jmdns = getOrCreateJmdns();
            Class<?> serviceInfoClass = Class.forName("javax.jmdns.ServiceInfo");
            mRaopServiceInfo = serviceInfoClass
                    .getMethod("create", String.class, String.class, int.class, int.class, int.class, java.util.Map.class)
                    .invoke(null,
                            "_raop._tcp.local.",
                            getDeviceName() + "@" + NetUtils.bytesToHex(getDeviceId()).replace(":", ""),
                            raopPort,
                            1, 0,
                            buildRaopTxt());
            jmdns.getClass().getMethod("registerService", serviceInfoClass).invoke(jmdns, mRaopServiceInfo);
            Log.i(TAG, "mDNS _raop._tcp registered on port " + raopPort);
            return true;
        } catch (ClassNotFoundException e) {
            Log.w(TAG, "jmdns not available for _raop._tcp — iPhone 屏幕镜像可能搜不到");
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "registerRaopMdns failed", t);
            return false;
        }
    }

    public synchronized void unregisterAllMdns() {
        if (mJmdnsInstance == null) return;
        try {
            // 先注销两个 service
            try {
                if (mAirplayServiceInfo != null) {
                    mJmdnsInstance.getClass()
                            .getMethod("unregisterService", Class.forName("javax.jmdns.ServiceInfo"))
                            .invoke(mJmdnsInstance, mAirplayServiceInfo);
                }
                if (mRaopServiceInfo != null) {
                    mJmdnsInstance.getClass()
                            .getMethod("unregisterService", Class.forName("javax.jmdns.ServiceInfo"))
                            .invoke(mJmdnsInstance, mRaopServiceInfo);
                }
            } catch (Throwable ignore) {}
            // 再关整个 JmDNS
            mJmdnsInstance.getClass().getMethod("close").invoke(mJmdnsInstance);
        } catch (Throwable t) { /* ignore */ }
        mJmdnsInstance = null;
        mAirplayServiceInfo = null;
        mRaopServiceInfo = null;
    }

    // ============ TXT 记录构建（严格对齐原生 dnssd.c 的标准字段！） ============

    /** _airplay._tcp TXT —— 对齐原生 dnssd.c */
    private java.util.Map<String, String> buildAirplayTxt() {
        java.util.HashMap<String, String> txt = new java.util.HashMap<>();
        txt.put("deviceid",  NetUtils.bytesToHex(getDeviceId()).replace(":", "").toUpperCase());
        // ★ 必须和原生层一致 —— iOS 靠这个判断支持 AirPlay 2 / 屏幕镜像
        txt.put("features",  "0x5A7FFFF7,0x1E");
        txt.put("srcvers",   "1.0.0");
        txt.put("model",     "AppleTV2,1");   // ★ iOS 认这个型号
        txt.put("pw",        "false");
        txt.put("pk",        "b07727d6f6cd6e08b58ede525ec3cdeaa252ad9f683feb212ef8a205246554e7");
        txt.put("pi",        "2e388006-13ba-4041-9a67-25dd4a43d536");  // ★ iOS 要这个 pairing id
        txt.put("rhd",       "1");
        return txt;
    }

    /**
     * _raop._tcp TXT —— 严格对齐 Shairport（iOS 肯定能发现的开源 AirPlay server）
     * 字段完全照抄 dns-sd -L c1d3f2d4dc41@TV 的结果
     */
    private java.util.Map<String, String> buildRaopTxt() {
        java.util.HashMap<String, String> txt = new java.util.HashMap<>();
        txt.put("txtvers", "1");
        txt.put("ch",      "2");
        txt.put("cn",      "0,1,3");      // Shairport 用 0,1,3
        txt.put("et",      "0,3,5");      // ★ 加密类型！Shairport 用这个
        txt.put("sv",      "false");      // Sender version
        txt.put("da",      "true");       // Decryption
        txt.put("sr",      "44100");
        txt.put("ss",      "16");
        txt.put("pw",      "false");
        txt.put("vn",      "3");          // ★ 协议版本 3（不是 65537！）
        txt.put("tp",      "UDP");
        txt.put("md",      "0,1,2");
        txt.put("vs",      "220.68");     // ★ Shairport 的版本号
        txt.put("sm",      "false");      // ★ supports mirroring
        txt.put("ek",      "1");          // ★ encryption key
        txt.put("sf",      "0x4");
        txt.put("am",      "Shairport,1"); // ★ 和 Shairport 一样的型号
        // Shairport 的 pk — 随便一个，iOS 可能不校验
        txt.put("pk",      "0e6b35345409a4fa1c87f2a473ea9f9031864927b0b3ffd5cb80494a5f493954");
        // ★ 注意：没有 ft、pi、vv — Shairport 就没这些字段！
        return txt;
    }
}
