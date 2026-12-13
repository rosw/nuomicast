package com.zxt.dlna.dmp;

import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import com.zxt.dlna.dmp.airplay.NALPacket;
import com.zxt.dlna.dmp.airplay.PCMPacket;
import com.zxt.dlna.dmp.airplay.AudioPlayer;
import com.zxt.dlna.dmp.airplay.VideoPlayer;

/**
 * RaopServer —— JNI 桥接层：native RAOP/AirPlay ↔ Java 层 VideoPlayer/AudioPlayer
 *
 * ★ 生命周期（原 demo 没实现清理，这里补全）：
 *   1. startServer() → native start → mDNS 注册 → RAOP 准备接流
 *   2. surfaceChanged() → new VideoPlayer(surface)
 *      onRecvVideoData() → VideoPlayer.addPacker()
 *      onRecvAudioData() → AudioPlayer.addPacker()
 *   3. stopServer()  → native stop → 先 AudioPlayer.stopPlay() 再 VideoPlayer.stopPlay()
 *      surfaceDestroyed() → stop VideoPlayer（但 AudioPlayer 保留，音频不依赖 Surface）
 *
 *   顺序很重要：先停 native（不再推数据）→ 再停 player（不再消费数据）
 *   否则可能出现 native 还在推但 player 已经 stop 的竞态。
 *
 * ★ 配对（Step 5）：
 *   原 demo 没有配对码的 JNI 回调（native pairing.c 处理完 pair-setup 直接返回）。
 *   家庭场景下 AirPlay Mirroring 通常不需要配对。如果需要配对 UI：
 *     1. 给 jni_raop_server.cpp 加 OnPairCode 回调 + Java 层方法 RaopServer.onPairCode(String)
 *     2. 在 raop_handlers.h 的 pair-setup handler 里调 native 回调
 *   RaopServer.OnPairListener 接口已预留，将来接 native 回调时只需要 setListener()。
 */
public class RaopServer implements SurfaceHolder.Callback {

    static {
        System.loadLibrary("raopserver_android");
    }

    private static final String TAG = "RaopServer";

    // ============ 配对回调接口（预留，接 native JNI 后生效） ============

    public interface OnPairListener {
        /**
         * native 层收到 pair-setup 请求时回调。
         * @param deviceName  发起配对的 Apple 设备名（如 "John's iPhone"）
         * @param pairCode    6 位数字配对码
         */
        void onPairRequest(String deviceName, String pairCode);

        /** 配对完成（可能成功或失败，native 层通知） */
        void onPairResult(boolean success);
    }

    private OnPairListener mPairListener;
    public void setOnPairListener(OnPairListener l) { mPairListener = l; }

    // ============ 连接通知（第一帧视频到达时触发一次） ============

    public interface OnConnectListener {
        /** Mirroring 第一帧 H.264 到达 —— AirPlay 屏幕镜像连接成功 */
        void onMirroringConnected();
        /** Mirroring 连接断开（native 层不再推数据） */
        void onMirroringDisconnected();
    }

    private OnConnectListener mConnectListener;
    public void setOnConnectListener(OnConnectListener l) { mConnectListener = l; }

    /** 内部标记 —— 只在第一次帧到达时通知一次 */
    private boolean mMirroringNotified = false;

    private VideoPlayer mVideoPlayer;
    private AudioPlayer mAudioPlayer;
    private final SurfaceView mSurfaceView;
    private long mServerId = 0;
    private volatile boolean mStopped = false;

    public RaopServer(SurfaceView surfaceView) {
        mSurfaceView = surfaceView;
        mSurfaceView.getHolder().addCallback(this);
        // Audio 在 Surface 出现前就准备好（iOS 先推音频后推视频）
        mAudioPlayer = new AudioPlayer();
    }

    // ============ JNI 数据回调 ============

    /** native 层收到 H.264 NAL 帧 → 喂 MediaCodec */
    public void onRecvVideoData(byte[] nal, int nalType,
                                long dts, long pts, int width, int height) {
        if (mStopped || mVideoPlayer == null) return;

        // ★ 第一帧到达 → 通知连接成功（只通知一次）
        if (!mMirroringNotified) {
            mMirroringNotified = true;
            Log.i(TAG, "Mirroring first frame received → connected");
            if (mConnectListener != null) {
                try { mConnectListener.onMirroringConnected(); } catch (Throwable ignore) {}
            }
        }

        NALPacket p = new NALPacket();
        p.nalData = nal;
        p.nalType = nalType;
        p.pts = pts;
        p.width = width;
        p.height = height;
        mVideoPlayer.addPacker(p);
    }

    /** native 层收到 PCM 数据 → 喂 AudioTrack */
    public void onRecvAudioData(short[] pcm, long pts) {
        if (mStopped || mAudioPlayer == null) return;
        PCMPacket p = new PCMPacket();
        p.data = pcm;
        p.pts = pts;
        mAudioPlayer.addPacker(p);
    }

    // ============ Surface 生命周期 ============

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.i(TAG, "surfaceCreated: " + holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // Surface 就绪 → 启动 VideoPlayer
        // 如果之前已经有（比如旋转重建），先 stop 再 new
        if (mVideoPlayer != null) {
            Log.w(TAG, "surfaceChanged but VideoPlayer already exists, restarting");
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }
        mVideoPlayer = new VideoPlayer(holder.getSurface());
        Log.i(TAG, "VideoPlayer created, surface=" + holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "surfaceDestroyed — stopping VideoPlayer");
        // Surface 被销毁 → 停 VideoPlayer（MediaCodec 绑定 Surface，Surface 没了就必须释放）
        if (mVideoPlayer != null) {
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }
        // AudioPlayer 不依赖 Surface，保留
    }

    // ============ Native Server 生命周期 ============

    public synchronized void startServer(String deviceName, byte[] hdAddr, int airplayPort) {
        if (mServerId != 0) {
            Log.w(TAG, "startServer already running, skip");
            return;
        }
        mStopped = false;
        mServerId = start(deviceName, hdAddr, airplayPort);
        Log.i(TAG, "native start → serverId=" + mServerId);
    }

    /**
     * 完整停止链路：native stop → player stop → 清理
     * 顺序不能反：先停 native（不再推数据）→ 再停 player（不再消费数据）
     */
    public synchronized void stopServer() {
        mStopped = true;
        Log.i(TAG, "stopServer begin");

        // 通知连接断开（如果之前连过）
        if (mMirroringNotified && mConnectListener != null) {
            try { mConnectListener.onMirroringDisconnected(); } catch (Throwable ignore) {}
        }
        mMirroringNotified = false;

        // 1. 先停 native（不再接收 RAOP 连接，不再推数据到 Java 层）
        if (mServerId != 0) {
            try {
                stop(mServerId);
            } catch (Throwable t) {
                Log.w(TAG, "native stop failed", t);
            }
            mServerId = 0;
        }

        // 2. 停 VideoPlayer（依赖 Surface，必须在 Surface 还活着时 stop 才安全）
        if (mVideoPlayer != null) {
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }

        // 3. 停 AudioPlayer（独立）
        if (mAudioPlayer != null) {
            mAudioPlayer.stopPlay();
            mAudioPlayer = null;
        }

        Log.i(TAG, "stopServer done");
    }

    public int getPort() {
        if (mServerId != 0) {
            try { return getPort(mServerId); } catch (Throwable ignore) {}
        }
        return 0;
    }

    // ============ JNI ============

    private native long start(String deviceName, byte[] hdAddr, int airplayPort);
    private native void stop(long serverId);
    private native int getPort(long serverId);
}
