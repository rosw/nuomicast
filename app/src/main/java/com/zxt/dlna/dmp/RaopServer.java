package com.zxt.dlna.dmp;

import android.content.Context;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import com.zxt.dlna.dmp.airplay.NALPacket;
import com.zxt.dlna.dmp.airplay.PCMPacket;
import com.zxt.dlna.dmp.airplay.AudioPlayer;
import com.zxt.dlna.dmp.airplay.VideoPlayer;

/**
 * RaopServer —— JNI 桥接层：native RAOP/AirPlay ↔ Java VideoPlayer/AudioPlayer
 *
 * ★ 两阶段生命周期（关键：native start 不需要 SurfaceView！）：
 *
 *   Stage 1 — AirPlayService.onCreate 里 startServer()
 *     → native raop_server_start → _raop._tcp mDNS 注册 → iOS 能发现设备
 *     → VideoPlayer/AudioPlayer 还没建 —— onRecvVideoData/onRecvAudioData 只暂存
 *
 *   Stage 2 — GPlayer Mirroring 模式 attachActivitySurface()
 *     → VideoPlayer 在 surfaceChanged 时自动 init MediaCodec
 *     → AudioPlayer 已在 Stage 1 构造好，直接开始消费
 *     → 第一帧如果已经到了，会立即喂 VideoPlayer
 *
 * ★ 全局单例 —— 整个 App 只有一个 native RaopServer 实例
 *   Service 持有 → Activity 通过 attachActivitySurface() 拿实例 → attach SurfaceView
 *
 * ★ 停止链路：
 *   Activity.exit()  → detachSurface()（stop Video/AudioPlayer, native 继续监听）
 *   Service.stop()    → stopServer()（native stop，彻底关闭）
 */
public class RaopServer implements SurfaceHolder.Callback {

    private static final String TAG = "RaopServer";

    // ★ JNI 动态库加载 —— 必须在任何 native 方法调用前执行
    static {
        try {
            System.loadLibrary("raopserver_android");
            Log.i(TAG, "libraopserver_android.so loaded OK");
        } catch (Throwable t) {
            Log.e(TAG, "libraopserver_android.so load FAILED — AirPlay mirroring disabled", t);
        }
    }

    // ============ 全局单例 ============

    private static RaopServer mInstance;

    /** Service 里 start 完后 Activity 可以拿到实例来 attach Surface */
    public static synchronized RaopServer getInstance() { return mInstance; }

    /** Activity 提供 SurfaceView 的轻量 attach（native 已经在跑了） */
    public static synchronized RaopServer attachActivitySurface(SurfaceView surfaceView) {
        if (mInstance == null) {
            Log.e(TAG, "attachActivitySurface: no RaopServer instance! Service didn't start?");
            return null;
        }
        mInstance.mSurfaceView = surfaceView;
        surfaceView.getHolder().addCallback(mInstance);
        mInstance.mOwnSurfaceView = false;
        Log.i(TAG, "attachActivitySurface: attached");
        return mInstance;
    }

    // ============ 回调接口 ============

    public interface OnPairListener {
        void onPairRequest(String deviceName, String pairCode);
        void onPairResult(boolean success);
    }

    public interface OnConnectListener {
        void onMirroringConnected();
        void onMirroringDisconnected();
    }

    private OnPairListener mPairListener;
    public void setOnPairListener(OnPairListener l) { mPairListener = l; }

    private OnConnectListener mConnectListener;
    public void setOnConnectListener(OnConnectListener l) { mConnectListener = l; }

    private boolean mMirroringNotified = false;

    // ============ 成员 ============

    private VideoPlayer mVideoPlayer;
    private AudioPlayer mAudioPlayer;
    private SurfaceView mSurfaceView;
    private boolean mOwnSurfaceView = false;
    private long mServerId = 0;
    private volatile boolean mStopped = false;

    /** 第一帧 Video 到达后要发的 Intent action（通常是拉起 GPlayer Mirroring） */
    private Context mContext;
    private String mFirstFrameIntentAction;
    private boolean mFirstFrameFired = false;

    RaopServer(SurfaceView surfaceView) {
        mSurfaceView = surfaceView;
        if (surfaceView != null) {
            mOwnSurfaceView = true;
            surfaceView.getHolder().addCallback(this);
        }
        // Audio 在 Surface 出现前就准备好（iOS 先推音频后推视频）
        mAudioPlayer = new AudioPlayer();
    }

    /** Service 里起 native server（mDNS 注册 + RAOP 监听）—— 不需要 SurfaceView */
    public synchronized boolean startServer(Context ctx,
                                            String deviceName, byte[] hdAddr, int airplayPort,
                                            String firstFrameIntentAction,
                                            SurfaceView optionalSurfaceView) {
        if (mServerId != 0) {
            Log.w(TAG, "startServer already running, skip");
            if (optionalSurfaceView != null) attachSurface(optionalSurfaceView);
            return false;
        }
        mStopped = false;
        mContext = ctx;
        mFirstFrameIntentAction = firstFrameIntentAction;
        mFirstFrameFired = false;
        mServerId = start(deviceName, hdAddr, airplayPort);
        mInstance = this;
        Log.i(TAG, "native start → serverId=" + mServerId + ", port=" + getPort());
        if (optionalSurfaceView != null) attachSurface(optionalSurfaceView);
        return true;
    }

    // ============ Activity attach / detach Surface ============

    public void attachSurface(SurfaceView surfaceView) {
        mSurfaceView = surfaceView;
        surfaceView.getHolder().addCallback(this);
        mOwnSurfaceView = false;
        Log.i(TAG, "attachSurface: registered callback");
    }

    /** Activity 退出前调用 —— 停 VideoPlayer/AudioPlayer 但 native 继续跑（等下次 Mirroring） */
    public synchronized void detachSurface() {
        Log.i(TAG, "detachSurface");
        if (mVideoPlayer != null) {
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }
        if (mAudioPlayer != null) {
            mAudioPlayer.stopPlay();
            mAudioPlayer = new AudioPlayer();  // 重建空的，下次 attachSurface 时 audio_process 能用
        }
        mMirroringNotified = false;
    }

    // ============ JNI 数据回调 ============

    public void onRecvVideoData(byte[] nal, int nalType,
                                long dts, long pts, int width, int height) {
        if (mStopped) return;

        // ★ 第一帧到达 → 通知连接 + 如果没 Activity 则发 Intent 拉起 GPlayer Mirroring
        if (!mMirroringNotified) {
            mMirroringNotified = true;
            Log.i(TAG, "Mirroring first frame → VideoSize=" + width + "x" + height);
            if (mConnectListener != null) {
                try { mConnectListener.onMirroringConnected(); } catch (Throwable ignore) {}
            }
            if (!mFirstFrameFired && mContext != null && mFirstFrameIntentAction != null) {
                mFirstFrameFired = true;
                try {
                    android.content.Intent intent = new android.content.Intent(mFirstFrameIntentAction);
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    mContext.startActivity(intent);
                    Log.i(TAG, "First frame → launched GPlayer");
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to launch GPlayer on first frame", t);
                }
            }
        }

        if (mVideoPlayer != null) {
            NALPacket p = new NALPacket();
            p.nalData = nal;
            p.nalType = nalType;
            p.pts = pts;
            p.width = width;
            p.height = height;
            mVideoPlayer.addPacker(p);
        }
    }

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
        Log.i(TAG, "surfaceCreated");
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "surfaceChanged → create VideoPlayer, surface=" + holder.getSurface());
        if (mVideoPlayer != null) {
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }
        mVideoPlayer = new VideoPlayer(holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "surfaceDestroyed → stop VideoPlayer");
        if (mVideoPlayer != null) {
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }
    }

    // ============ 完整停止 ============

    public synchronized void stopServer() {
        mStopped = true;
        Log.i(TAG, "stopServer begin, serverId=" + mServerId);

        if (mMirroringNotified && mConnectListener != null) {
            try { mConnectListener.onMirroringDisconnected(); } catch (Throwable ignore) {}
        }
        mMirroringNotified = false;

        if (mVideoPlayer != null) { mVideoPlayer.stopPlay(); mVideoPlayer = null; }
        if (mAudioPlayer != null) { mAudioPlayer.stopPlay(); mAudioPlayer = null; }

        if (mServerId != 0) {
            try { stop(mServerId); } catch (Throwable t) { Log.w(TAG, "native stop failed", t); }
            mServerId = 0;
        }

        if (mInstance == this) mInstance = null;
        Log.i(TAG, "stopServer done");
    }

    public int getPort() {
        if (mServerId != 0) {
            try { return getPort(mServerId); } catch (Throwable ignore) {}
        }
        return 0;
    }

    public boolean isStarted() { return mServerId != 0; }

    // ============ JNI ============

    private native long start(String deviceName, byte[] hdAddr, int airplayPort);
    private native void stop(long serverId);
    private native int getPort(long serverId);
}
