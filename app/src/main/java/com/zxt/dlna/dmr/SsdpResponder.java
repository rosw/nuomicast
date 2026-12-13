package com.zxt.dlna.dmr;

import android.content.Context;
import android.util.Log;

import org.fourthline.cling.android.AndroidUpnpService;
import org.fourthline.cling.model.meta.Device;
import org.fourthline.cling.model.meta.Service;
import org.fourthline.cling.transport.Router;
import org.fourthline.cling.model.NetworkAddress;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 自建 SSDP 响应器。
 *
 * 背景：乐播投屏（com.hpplay.happyplay.aw / talk）会自启动并独占 UDP 1900，
 * Cling 的 SSDP socket 绑不上，导致第三方控制点（咪咕、腾讯视频等）搜不到本机。
 *
 * 这里用 SO_REUSEADDR 抢一个 1900 的共享 socket，自己解析 M-SEARCH 并返回
 * Cling 的设备描述地址，绕开 Cling 的绑定失败问题。
 */
public class SsdpResponder {

    private static final String TAG = "SsdpResponder";

    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    /** 控制点缓存时长，缩短到 5 分钟后过期，设备换 IP/重启后能较快刷新 */
    private static final int MAX_AGE = 300;
    /** ★ 固定周期广播 NOTIFY alive：不再依赖 receive 超时，避免被入向报文无限推迟 */
    private static final long NOTIFY_INTERVAL_MS = 10 * 1000L;
    /** 每轮每个 target 连发几遍，抵消 UDP 丢包 */
    private static final int NOTIFY_REPEAT = 2;
    private static final String SERVER = "Linux/3.14.29 UPnP/1.0 NuomiCast/1.0";

    private final Context mContext;
    private final Device<?, ?, ?> mDevice;

    private volatile boolean mRunning;
    private Thread mThread;
    private MulticastSocket mSocket;

    private String mUdn;             // uuid:xxxx
    private String mDeviceType;      // urn:schemas-upnp-org:device:MediaRenderer:1
    private String mLocation;        // http://ip:port/upnp/dev/<udn>/desc
    private final List<String> mTargets = new ArrayList<String>();

    public SsdpResponder(Context context, AndroidUpnpService upnpService, Device<?, ?, ?> device) {
        mContext = context.getApplicationContext();
        mDevice = device;
        try {
            mUdn = device.getIdentity().getUdn().getIdentifierString();
            mDeviceType = device.getType().toString();
            mLocation = buildLocation(upnpService, device);
        } catch (Throwable t) {
            Log.e(TAG, "read device identity failed", t);
        }
    }

    /**
     * Cling 1.x 的本地设备没有 descriptorURL，这里按 Namespace 规则自己拼：
     * http://<streamServer ip>:<port><basePath>/dev/<udnIdentifier>/desc
     */
    private String buildLocation(AndroidUpnpService upnpService, Device<?, ?, ?> device) {
        try {
            Router router = upnpService.get().getRouter();
            List<NetworkAddress> servers = router.getActiveStreamServers(null);
            if (servers == null || servers.isEmpty()) {
                Log.w(TAG, "no active stream server");
                return null;
            }
            NetworkAddress na = servers.get(0);
            String basePath = "";
            try {
                basePath = upnpService.getConfiguration().getNamespace().getBasePath().getPath();
            } catch (Throwable ignored) {
            }
            String udnId = device.getIdentity().getUdn().getIdentifierString();
            String url = "http://" + na.getAddress().getHostAddress() + ":" + na.getPort()
                    + basePath + "/dev/" + udnId + "/desc";
            Log.i(TAG, "location = " + url);
            return url;
        } catch (Throwable t) {
            Log.e(TAG, "buildLocation failed", t);
            return null;
        }
    }

    public void start() {
        if (mRunning) return;
        if (mDevice == null || mLocation == null || mUdn == null) {
            Log.w(TAG, "missing device/location, skip. location=" + mLocation + " udn=" + mUdn);
            return;
        }

        mTargets.clear();
        mTargets.add("upnp:rootdevice");
        mTargets.add(mUdn);
        mTargets.add(mDeviceType);
        try {
            Object[] services = mDevice.getServices();
            for (Object o : services) {
                Service<?, ?> s = (Service<?, ?>) o;
                mTargets.add(s.getServiceType().toString());
            }
        } catch (Throwable t) {
            Log.w(TAG, "collect service types failed", t);
        }

        mRunning = true;
        mThread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "ssdp-responder");
        mThread.setDaemon(true);
        mThread.start();
        Log.i(TAG, "started, location=" + mLocation + " targets=" + mTargets.size());
    }

    public void stop() {
        mRunning = false;
        closeSocket();
        Thread t = mThread;
        mThread = null;
        if (t != null) t.interrupt();
        Log.i(TAG, "stopped");
    }

    private void loop() {
        while (mRunning) {
            try {
                openSocket();
                if (mSocket == null) {
                    // 端口被独占，稍后重试（乐播退出后可以恢复）
                    Thread.sleep(5000);
                    continue;
                }
                Log.i(TAG, "socket bound on " + SSDP_PORT);
                // 启动时连发 3 轮，让刚打开的控制点尽快发现本机
                for (int i = 0; i < 3 && mRunning && mSocket != null; i++) {
                    sendNotifyAlive();
                    if (i < 2) Thread.sleep(300);
                }
                long lastNotify = System.currentTimeMillis();

                byte[] buf = new byte[8192];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                while (mRunning && mSocket != null) {
                    pkt.setLength(buf.length);
                    try {
                        mSocket.receive(pkt);
                        try {
                            onPacket(pkt);
                        } catch (Throwable t) {
                            Log.w(TAG, "handle packet failed", t);
                        }
                    } catch (java.net.SocketTimeoutException te) {
                        // 1s 一次的定时唤醒，下面统一判断是否需要周期广播
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastNotify >= NOTIFY_INTERVAL_MS) {
                        lastNotify = now;
                        sendNotifyAlive();
                    }
                }
            } catch (Throwable t) {
                if (mRunning) {
                    Log.w(TAG, "loop error: " + t);
                }
            } finally {
                closeSocket();
            }
            if (mRunning) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private void openSocket() {
        try {
            MulticastSocket socket = new MulticastSocket(null);
            socket.setReuseAddress(true);
            socket.setTimeToLive(4);
            socket.setSoTimeout(1000);
            socket.bind(new InetSocketAddress(SSDP_PORT));

            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            InetAddress local = InetAddress.getByName(localIp());
            NetworkInterface nif = NetworkInterface.getByInetAddress(local);
            if (nif != null) {
                socket.setNetworkInterface(nif);
                socket.joinGroup(new InetSocketAddress(group, SSDP_PORT), nif);
                Log.i(TAG, "joined multicast on " + nif.getName() + " / " + local.getHostAddress());
            } else {
                socket.joinGroup(group);
                Log.i(TAG, "joined multicast (default iface) / " + local.getHostAddress());
            }
            mSocket = socket;
        } catch (Throwable t) {
            Log.w(TAG, "bind 1900 failed: " + t);
            mSocket = null;
        }
    }

    private void closeSocket() {
        MulticastSocket s = mSocket;
        mSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void onPacket(DatagramPacket pkt) throws IOException {
        String text = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
        if (!text.startsWith("M-SEARCH")) return;

        String st = header(text, "ST");
        if (st == null) return;
        st = st.trim();

        if ("ssdp:all".equals(st)) {
            // ssdp:all 需要为每个目标各回一条
            for (String target : mTargets) {
                sendSearchResponse(pkt, target, buildUsn(target));
            }
            return;
        }
        if (!mTargets.contains(st)) return;
        sendSearchResponse(pkt, st, buildUsn(st));
    }

    private String buildUsn(String st) {
        if ("upnp:rootdevice".equals(st)) {
            return mUdn + "::upnp:rootdevice";
        }
        if (mUdn.equals(st)) {
            return mUdn;
        }
        return mUdn + "::" + st;
    }

    private void sendSearchResponse(DatagramPacket req, String st, String usn) {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 200 OK\r\n");
        sb.append("CACHE-CONTROL: max-age=").append(MAX_AGE).append("\r\n");
        sb.append("DATE: ").append(httpDate()).append("\r\n");
        sb.append("EXT:\r\n");
        sb.append("LOCATION: ").append(mLocation).append("\r\n");
        sb.append("SERVER: ").append(SERVER).append("\r\n");
        sb.append("ST: ").append(st).append("\r\n");
        sb.append("USN: ").append(usn).append("\r\n");
        sb.append("BOOTID.UPNP.ORG: 1\r\n");
        sb.append("CONFIGID.UPNP.ORG: 1\r\n");
        sb.append("\r\n");
        sendRaw(sb.toString().getBytes(), req.getAddress(), req.getPort());
        Log.i(TAG, "→ M-SEARCH reply st=" + st + " to " + req.getAddress().getHostAddress() + ":" + req.getPort());
    }

    /** 公告一轮 NOTIFY alive（每个 target 连发 NOTIFY_REPEAT 遍，抗丢包） */
    private void sendNotifyAlive() {
        for (int round = 0; round < NOTIFY_REPEAT; round++) {
            for (String nt : mTargets) {
                StringBuilder sb = new StringBuilder();
                sb.append("NOTIFY * HTTP/1.1\r\n");
                sb.append("HOST: ").append(SSDP_ADDR).append(":").append(SSDP_PORT).append("\r\n");
                sb.append("CACHE-CONTROL: max-age=").append(MAX_AGE).append("\r\n");
                sb.append("LOCATION: ").append(mLocation).append("\r\n");
                sb.append("SERVER: ").append(SERVER).append("\r\n");
                sb.append("NT: ").append(nt).append("\r\n");
                sb.append("NTS: ssdp:alive\r\n");
                sb.append("USN: ").append(buildUsn(nt)).append("\r\n");
                sb.append("BOOTID.UPNP.ORG: 1\r\n");
                sb.append("\r\n");
                try {
                    byte[] data = sb.toString().getBytes();
                    DatagramPacket p = new DatagramPacket(data, data.length,
                            InetAddress.getByName(SSDP_ADDR), SSDP_PORT);
                    MulticastSocket s = mSocket;
                    if (s != null) s.send(p);
                } catch (Throwable t) {
                    Log.w(TAG, "notify failed: " + t);
                }
            }
            if (round + 1 < NOTIFY_REPEAT) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }
        Log.i(TAG, "sent NOTIFY alive x" + (mTargets.size() * NOTIFY_REPEAT));
    }

    private void sendRaw(byte[] data, InetAddress addr, int port) {
        try {
            MulticastSocket s = mSocket;
            if (s == null) return;
            s.send(new DatagramPacket(data, data.length, addr, port));
        } catch (Throwable t) {
            Log.w(TAG, "send failed: " + t);
        }
    }

    private static String header(String text, String name) {
        String[] lines = text.split("\r\n");
        for (String line : lines) {
            int idx = line.indexOf(':');
            if (idx <= 0) continue;
            if (line.substring(0, idx).trim().equalsIgnoreCase(name)) {
                return line.substring(idx + 1).trim();
            }
        }
        return null;
    }

    private static String httpDate() {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date());
    }

    private String localIp() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    mContext.getSystemService(Context.WIFI_SERVICE);
            int ip = wm.getConnectionInfo().getIpAddress();
            if (ip != 0) {
                return String.format(Locale.US, "%d.%d.%d.%d",
                        ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
            }
        } catch (Throwable ignored) {
        }
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (Throwable t) {
            return "127.0.0.1";
        }
    }
}
