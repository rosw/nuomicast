package com.zxt.dlna.dmp;

import com.zxt.dlna.dmp.airplay.NetUtils;

import android.util.Log;

import java.io.IOException;
import java.io.PrintWriter;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * AirPlay Video HTTP 端点实现 —— 全部作为 AirPlayHttpServer 的内部类
 *
 * 协议规范: https://nto.github.io/AirPlay.html#video
 */
class AirPlayServlets {

    /** GET /server-info —— iPhone 探测我们支持什么 */
    static class ServerInfoServlet extends HttpServlet {
        private final AirPlayHttpServer mServer;
        ServerInfoServlet(AirPlayHttpServer server) { mServer = server; }

        @Override
        protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentType("text/x-apple-plist+xml");
            // iPhone 只关心几个 key，用最小 XML plist 足够
            String mac = NetUtils.bytesToHex(mServer.getDeviceId()).replace(":", "");
            String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
                    + "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"
                    + "<plist version=\"1.0\"><dict>"
                    + "<key>deviceid</key><string>" + mac + "</string>"
                    + "<key>features</key><integer>" + mServer.getFeatures() + "</integer>"
                    + "<key>model</key><string>" + android.os.Build.MODEL + "</string>"
                    + "<key>srcvers</key><string>1.0.0</string>"
                    + "</dict></plist>";
            try (PrintWriter w = resp.getWriter()) { w.write(xml); }
            Log.d("AirPlayHttp", "GET /server-info → 200");
        }
    }

    /** POST /play —— iPhone 告诉我们视频 URL，我们自己拉（和 DLNA Video 同构） */
    static class PlayServlet extends HttpServlet {
        private final AirPlayHttpServer mServer;
        PlayServlet(AirPlayHttpServer server) { mServer = server; }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            // AirPlay 协议约定：视频 URL 在 Content-Location header 里
            String contentLocation = req.getHeader("Content-Location");
            String startPosStr = req.getHeader("Start-Position");

            float startPos = 0f;
            if (startPosStr != null) {
                try { startPos = Float.parseFloat(startPosStr); } catch (Exception ignore) {}
            }

            Log.i("AirPlayHttp", "POST /play: Content-Location=" + contentLocation
                    + ", Start-Position=" + startPos);

            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentLength(0);

            if (contentLocation != null && mServer.getListener() != null) {
                mServer.getListener().onPlay(contentLocation, startPos);
            }
        }
    }

    /** POST /rate —— 改变播放速度。0 = 暂停，1 = 正常 */
    static class RateServlet extends HttpServlet {
        private final AirPlayHttpServer mServer;
        RateServlet(AirPlayHttpServer server) { mServer = server; }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String rateStr = req.getHeader("Rate");
            float rate = 1f;
            if (rateStr != null) {
                try { rate = Float.parseFloat(rateStr); } catch (Exception ignore) {}
            }
            Log.i("AirPlayHttp", "POST /rate: " + rate);
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentLength(0);
            if (mServer.getListener() != null) mServer.getListener().onRate(rate);
        }
    }

    /** POST /scrub —— 跳到相对位置（0~1） */
    static class ScrubServlet extends HttpServlet {
        private final AirPlayHttpServer mServer;
        ScrubServlet(AirPlayHttpServer server) { mServer = server; }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String posStr = req.getHeader("position");
            double pos = 0;
            if (posStr != null) {
                try { pos = Double.parseDouble(posStr); } catch (Exception ignore) {}
            }
            Log.i("AirPlayHttp", "POST /scrub: " + pos);
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentLength(0);
            if (mServer.getListener() != null) mServer.getListener().onScrub(pos);
        }
    }

    /** POST /stop —— iPhone 让我们停 */
    static class StopServlet extends HttpServlet {
        private final AirPlayHttpServer mServer;
        StopServlet(AirPlayHttpServer server) { mServer = server; }

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            Log.i("AirPlayHttp", "POST /stop");
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentLength(0);
            if (mServer.getListener() != null) mServer.getListener().onStop();
        }
    }

    /** POST /reverse —— PTTH 反向事件通道（iPhone 升级协议用来收事件） */
    static class ReverseServlet extends HttpServlet {
        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            String upgrade = req.getHeader("Upgrade");
            Log.i("AirPlayHttp", "POST /reverse, Upgrade=" + upgrade);
            // 我们不支持反向事件推送，直接 200 OK
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentLength(0);
        }
    }

    /** PUT /photo —— iPhone 推 JPEG 图片 */
    static class PhotoServlet extends HttpServlet {
        private final AirPlayHttpServer mServer;
        PhotoServlet(AirPlayHttpServer server) { mServer = server; }

        @Override
        protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            // Photo 功能暂不实现（AirPlay Mirroring 已覆盖屏幕显示）
            Log.i("AirPlayHttp", "PUT /photo (ignored)");
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentLength(0);
        }
    }
}
