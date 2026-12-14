package com.zxt.dlna.dmp;

import com.zxt.dlna.activity.SettingActivity;
import com.zxt.dlna.dmp.airplay.NetUtils;

import android.content.Context;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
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
 * mDNS 注册用 Android 原生 NsdManager（走系统 mdnsd daemon），
 * 而不是 jmdns（纯 Java UDP 组播）—— 老 YUNOS 盒子的 netd 会拦用户态 224.0.0.251 UDP 入站。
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

    // ★ 对外统一声明的能力位 —— mDNS TXT 和 /info 必须一致。
    //   取值/形态严格对齐 air-display/apsdk-public（可用的开源接收器，iOS 投屏实测通过）：
    //   单值 0x527FFFF7，不带 ",0x1E" 高位。
    static final String FEATURES_TXT = "0x527FFFF7";
    static final long FEATURES_64 = 0x527FFFF7L;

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
            ctx.addServlet(new ServletHolder(new AirPlayServlets.InfoServlet(this)),        "/info");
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

    // ============ mDNS 注册 —— 用 Android 原生 NsdManager ============
    // ★ 关键：老 YUNOS 盒子的 netd 会拦用户态 224.0.0.251 UDP 入站
    // jmdns 是纯 Java UDP 组播 → 只能发 announce，收不到 query → iOS 列表里看不到
    // NsdManager 走系统 daemon (mdnsd) → 内核层处理组播 → 不受 netd 限制

    private NsdManager mNsdManager;
    private NsdManager.RegistrationListener mAirplayListener;
    private NsdManager.RegistrationListener mRaopListener;
    private volatile boolean mAirplayRegistered;
    private volatile boolean mRaopRegistered;

    private NsdManager getNsdManager() {
        if (mNsdManager == null) {
            mNsdManager = (NsdManager) mContext.getSystemService(Context.NSD_SERVICE);
            Log.i(TAG, "NsdManager acquired: " + (mNsdManager != null));
        }
        return mNsdManager;
    }

    /**
     * ★ 公共：注册 _airplay._tcp
     * 注意 port 必须传 native RAOP 端口，不能传 Jetty 端口：
     * iOS 把 /info、/pair-setup、/pair-verify、/fp-setup 和 RTSP SETUP
     * 放在同一条 TCP 连接上完成，native 侧 pairing/fairplay 状态是 per-connection 的。
     */
    public boolean registerAirplayMdns(int port) {
        try {
            NsdManager nsd = getNsdManager();
            if (nsd == null) { Log.w(TAG, "NsdManager is null!"); return false; }
            // ★ _airplay._tcp 实例名必须是纯设备名（Apple 规范），不能带 MAC
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(getDeviceName());
            info.setServiceType("_airplay._tcp.");
            info.setPort(port);
            for (java.util.Map.Entry<String, String> e : buildAirplayTxt().entrySet()) {
                info.setAttribute(e.getKey(), e.getValue());
            }
            mAirplayListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo i) {
                    Log.i(TAG, "✅ NsdManager _airplay._tcp registered port=" + port);
                    mAirplayRegistered = true;
                }
                @Override public void onRegistrationFailed(NsdServiceInfo i, int code) {
                    Log.e(TAG, "❌ NsdManager _airplay._tcp failed code=" + code);
                }
                @Override public void onServiceUnregistered(NsdServiceInfo i) {
                    Log.i(TAG, "NsdManager _airplay._tcp unregistered");
                    mAirplayRegistered = false;
                }
                @Override public void onUnregistrationFailed(NsdServiceInfo i, int code) {
                    Log.w(TAG, "NsdManager _airplay._tcp unreg fail code=" + code);
                }
            };
            nsd.registerService(info, 1, mAirplayListener); // 1 = PROTOCOL_TCP
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "registerAirplayMdns failed", t);
            return false;
        }
    }

    /** ★ 公共：注册 _raop._tcp，指向原生 RAOP RTSP 端口 */
    public boolean registerRaopMdns(int raopPort) {
        try {
            NsdManager nsd = getNsdManager();
            if (nsd == null) { Log.w(TAG, "NsdManager is null!"); return false; }
            // ★ _raop._tcp 实例名必须是 MAC@设备名（Apple 规范），iOS 靠 @ 前段解析 deviceid
            String hwAddr = NetUtils.bytesToHex(getDeviceId()).replace(":", "").toLowerCase();
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(hwAddr + "@" + getDeviceName());
            info.setServiceType("_raop._tcp.");
            info.setPort(raopPort);
            for (java.util.Map.Entry<String, String> e : buildRaopTxt().entrySet()) {
                info.setAttribute(e.getKey(), e.getValue());
            }
            mRaopListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo i) {
                    Log.i(TAG, "✅ NsdManager _raop._tcp registered port=" + raopPort);
                    mRaopRegistered = true;
                }
                @Override public void onRegistrationFailed(NsdServiceInfo i, int code) {
                    Log.e(TAG, "❌ NsdManager _raop._tcp failed code=" + code);
                }
                @Override public void onServiceUnregistered(NsdServiceInfo i) {
                    Log.i(TAG, "NsdManager _raop._tcp unregistered");
                    mRaopRegistered = false;
                }
                @Override public void onUnregistrationFailed(NsdServiceInfo i, int code) {
                    Log.w(TAG, "NsdManager _raop._tcp unreg fail code=" + code);
                }
            };
            nsd.registerService(info, 1, mRaopListener); // 1 = PROTOCOL_TCP
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "registerRaopMdns failed", t);
            return false;
        }
    }

    public synchronized void unregisterAllMdns() {
        if (mNsdManager == null) return;
        if (mAirplayListener != null) {
            try { mNsdManager.unregisterService(mAirplayListener); } catch (Throwable ignore) {}
            mAirplayListener = null; mAirplayRegistered = false;
        }
        if (mRaopListener != null) {
            try { mNsdManager.unregisterService(mRaopListener); } catch (Throwable ignore) {}
            mRaopListener = null; mRaopRegistered = false;
        }
        Log.i(TAG, "All mDNS services unregistered via NsdManager");
    }

    public synchronized boolean isAnyMdnsRegistered() {
        return mAirplayRegistered || mRaopRegistered;
    }

    // ============ TXT 记录构建（严格对齐 Shairport TV） ============

    /** _airplay._tcp TXT —— 严格对齐同机型正常工作的投屏 App */
    private java.util.Map<String, String> buildAirplayTxt() {
        java.util.HashMap<String, String> txt = new java.util.HashMap<>();
        // ★ deviceid 必须小写 + 冒号，iOS 靠它和 _raop 条目交叉关联
        txt.put("deviceid",  NetUtils.bytesToHex(getDeviceId()).toLowerCase());
        txt.put("features",  FEATURES_TXT);
        txt.put("srcvers",   "220.68");
        txt.put("vv",        "2");
        txt.put("model",     "AppleTV3,1");
        txt.put("flags",     "0x4");
        txt.put("pw",        "0");
        txt.put("acl",       "0");
        txt.put("rsf",       "0");
        txt.put("gcgl",      "0");
        txt.put("vn",        "65537");
        txt.put("pi",        "2e388006-13ba-4041-9a67-25dd4a43d536");
        txt.put("pk",        "b07727d6f6cd6e08b58ede525ec3cdeaa252ad9f683feb212ef8a205246554e7");
        return txt;
    }

    /**
     * _raop._tcp TXT —— 严格对齐同机型正常工作的投屏 App
     * ★ 不能出现 sm=false（明确声明不支持镜像，iOS 会直接过滤）
     */
    private java.util.Map<String, String> buildRaopTxt() {
        java.util.HashMap<String, String> txt = new java.util.HashMap<>();
        txt.put("txtvers", "1");
        txt.put("ch",      "2");
        txt.put("cn",      "1,2,3");
        txt.put("da",      "true");
        // et = 支持的加密类型：0=不加密, 3=FairPlay, 5=FairPlay SAPv2.5。
        // 这里只声明 0/3：SAPv2.5（5）即使声明了也不做真加密，
        // 只要 /fp-setup2 回 200 空 body，iOS 就会退回明文继续（见 raop_handlers.h）。
        txt.put("et",      "0,3");
        txt.put("vv",      "2");
        txt.put("ft",      FEATURES_TXT);
        txt.put("am",      "AppleTV3,1");
        txt.put("md",      "0,1,2");
        txt.put("pw",      "false");
        txt.put("sr",      "44100");
        txt.put("ss",      "16");
        txt.put("sv",      "false");
        txt.put("tp",      "UDP");
        txt.put("sf",      "0x44");
        txt.put("vs",      "220.68");
        txt.put("vn",      "65537");
        txt.put("pk",      "b07727d6f6cd6e08b58ede525ec3cdeaa252ad9f683feb212ef8a205246554e7");
        return txt;
    }
}
