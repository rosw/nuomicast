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
    private static final int DEFAULT_PORT = 7100;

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
        mPort = DEFAULT_PORT;
    }

    public int getPort()    { return mPort; }
    public boolean isRunning() { return mRunning; }

    public synchronized boolean start() {
        if (mRunning) return true;
        try {
            mJettyServer = new Server(mPort);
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

            // 注册 mDNS —— 让 iPhone 发现我们是一个支持 Video 的 AirPlay 设备
            registerMdns();

            mRunning = true;
            Log.i(TAG, "AirPlay Video HTTP Server started on port " + mPort);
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
            unregisterMdns();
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

    // ============ mDNS 注册 ============

    private Object mJmdnsInstance;

    /** 用 jmdns 注册 _airplay._tcp，指向我们的 HTTP Server 端口 */
    private void registerMdns() {
        // jmdns 类是 lazy loaded（Android 首次调用时才初始化），用反射避免没装时崩溃
        try {
            Class<?> jmdnsClass = Class.forName("javax.jmdns.JmDNS");
            Class<?> serviceInfoClass = Class.forName("javax.jmdns.ServiceInfo");

            java.net.InetAddress local = java.net.InetAddress.getByName(
                    com.zxt.dlna.application.BaseApplication.getHostAddress());

            Object jmdns = jmdnsClass.getMethod("create", java.net.InetAddress.class)
                    .invoke(null, local);
            mJmdnsInstance = jmdns;

            // _airplay._tcp.local.
            Object serviceInfo = serviceInfoClass
                    .getMethod("create", String.class, String.class, int.class, int.class, int.class, java.util.Map.class)
                    .invoke(null,
                            "_airplay._tcp.local.",
                            getDeviceName() + "@" + NetUtils.bytesToHex(getDeviceId()).replace(":", ""),
                            mPort,
                            1, 0,
                            buildMdnsTxt());
            jmdnsClass.getMethod("registerService", serviceInfoClass).invoke(jmdns, serviceInfo);

            Log.i(TAG, "mDNS _airplay._tcp registered on port " + mPort);
        } catch (ClassNotFoundException e) {
            Log.w(TAG, "jmdns not available, skip mDNS register — iPhone 只能手动输入 IP");
        } catch (Throwable t) {
            Log.w(TAG, "registerMdns failed", t);
        }
    }

    private void unregisterMdns() {
        if (mJmdnsInstance == null) return;
        try {
            mJmdnsInstance.getClass().getMethod("close").invoke(mJmdnsInstance);
        } catch (Throwable t) { /* ignore */ }
        mJmdnsInstance = null;
    }

    private java.util.Map<String, String> buildMdnsTxt() {
        java.util.HashMap<String, String> txt = new java.util.HashMap<>();
        txt.put("deviceid", NetUtils.bytesToHex(getDeviceId()).replace(":", "").toLowerCase());
        txt.put("features", Integer.toHexString(FEATURES));
        txt.put("model", android.os.Build.MODEL);
        txt.put("srcvers", "1.0.0");
        return txt;
    }
}
