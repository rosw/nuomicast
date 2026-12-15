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
        /** 镜像画面分辨率变化（手机横竖屏切换），需要重新按比例摆放 SurfaceView */
        void onVideoSizeChanged(int width, int height);
    }

    private OnPairListener mPairListener;
    public void setOnPairListener(OnPairListener l) { mPairListener = l; }

    private OnConnectListener mConnectListener;
    public void setOnConnectListener(OnConnectListener l) { mConnectListener = l; }

    private boolean mMirroringNotified = false;

    // ============ 成员 ============

    /** volatile：native 回调线程读，主线程（surfaceChanged）写 */
    private volatile VideoPlayer mVideoPlayer;

    // ★ iOS 的 SPS/PPS 只在镜像开始时发一次：如果那一刻 Surface 还没 ready，
    //   VideoPlayer 拿不到 csd-0/csd-1 就永远配不出 MediaCodec（黑屏），所以这里缓存补发
    private byte[] mCachedSpsPps;
    private int mCachedSpsWidth;
    private int mCachedSpsHeight;
    private long mCachedSpsPts;
    private int mVideoPacketCount = 0;

    /** 镜像视频的真实分辨率（SurfaceView 按它来调整显示比例） */
    private volatile int mVideoWidth = 0;
    private volatile int mVideoHeight = 0;

    public int getVideoWidth() { return mVideoWidth; }
    public int getVideoHeight() { return mVideoHeight; }

    // ★ GOP 缓存：从最近一个 IDR 开始到当前的所有视频包
    //   iOS 屏幕镜像的关键帧(IDR)只在镜像开始时发一次，解码器一旦重建
    //   （GPlayer 调整 SurfaceView 宽高比会再触发一次 surfaceChanged），
    //   新解码器只收到 P 帧就永远解不出画面 —— 表现为黑屏
    private static final int MAX_GOP_FRAMES = 900;
    private static final long MAX_GOP_BYTES = 8L * 1024 * 1024;
    private final java.util.ArrayDeque<NALPacket> mGopFrames = new java.util.ArrayDeque<>();
    private long mGopBytes = 0;

    /** 当前 VideoPlayer 绑定的 SurfaceHolder —— 同一个就只改尺寸，不要重建解码器 */
    private SurfaceHolder mPlayerHolder;
    private AudioPlayer mAudioPlayer;
    private SurfaceView mSurfaceView;
    private boolean mOwnSurfaceView = false;
    private long mServerId = 0;
    private volatile boolean mStopped = false;

    /** 第一帧 Video 到达后要发的 Intent action（通常是拉起 GPlayer Mirroring） */
    private Context mContext;
    private String mFirstFrameIntentAction;
    private boolean mFirstFrameFired = false;

    // ★ 镜像静默看门狗：iOS 断开镜像的 TEARDOWN 只在 native 层处理，Java 侧收不到任何通知，
    //   界面就会定格在最后一帧回不到首页。这里用「多久没收到视频包」判定断开，主动通知界面退出。
    private static final long MIRROR_IDLE_TIMEOUT_MS = 6000;
    private volatile long mLastVideoTs = 0;
    private android.os.Handler mWatchHandler;
    private final Runnable mIdleChecker = new Runnable() {
        @Override public void run() {
            if (mStopped) return;
            long last = mLastVideoTs;
            if (mMirroringNotified && last > 0
                    && android.os.SystemClock.elapsedRealtime() - last > MIRROR_IDLE_TIMEOUT_MS) {
                Log.i(TAG, "镜像静默超过 " + MIRROR_IDLE_TIMEOUT_MS + "ms → 判定断开，通知界面退出");
                mMirroringNotified = false;
                mFirstFrameFired = false;
                if (mConnectListener != null) {
                    try { mConnectListener.onMirroringDisconnected(); } catch (Throwable ignore) {}
                }
            }
            android.os.Handler h = mWatchHandler;
            if (h != null) h.postDelayed(this, 1000);
        }
    };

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
        // ★ 启动静默看门狗（每秒检查一次，静默 6 秒判定镜像已断开）
        if (mWatchHandler == null) {
            mWatchHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        }
        mWatchHandler.removeCallbacks(mIdleChecker);
        mWatchHandler.postDelayed(mIdleChecker, 1000);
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
        mPlayerHolder = null;
        if (mAudioPlayer != null) {
            mAudioPlayer.stopPlay();
            mAudioPlayer = new AudioPlayer();  // 重建空的，下次 attachSurface 时 audio_process 能用
        }
        mMirroringNotified = false;
        // ★ 重新武装「第一帧拉起 GPlayer」：否则断开镜像、退出界面后再投屏，
        //   新会话没有界面可显示，看起来就像“连不上”（只能重启 App）
        mFirstFrameFired = false;
    }

    // ============ JNI 数据回调 ============

    public void onRecvVideoData(byte[] nal, int nalType,
                                long dts, long pts, int width, int height) {
        if (mStopped) return;

        // ★ 有视频包进来就刷新时间戳，看门狗用它的"静默时长"判断镜像是否已断开
        mLastVideoTs = android.os.SystemClock.elapsedRealtime();

        if (width > 0 && height > 0) {
            boolean sizeChanged = (mVideoWidth != width || mVideoHeight != height);
            mVideoWidth = width;
            mVideoHeight = height;
            // ★ 手机横竖屏切换 → 分辨率变化，通知界面重新按比例摆放，否则画面被挤在旧区域里
            if (sizeChanged && mMirroringNotified && mConnectListener != null) {
                Log.i(TAG, "镜像分辨率变化 " + width + "x" + height + " → 通知界面重排");
                try { mConnectListener.onVideoSizeChanged(width, height); } catch (Throwable ignore) {}
            }
        }

        // ★ 缓存 SPS/PPS，等 Surface/VideoPlayer 就绪后补发
        if (nal != null && nal.length > 4 && (nal[4] & 0x1F) == 7) {
            boolean resChanged = (width != mCachedSpsWidth || height != mCachedSpsHeight);
            mCachedSpsPps = nal;
            mCachedSpsWidth = width;
            mCachedSpsHeight = height;
            mCachedSpsPts = pts;
            Log.i(TAG, "cache SPS/PPS len=" + nal.length + " size=" + width + "x" + height);
            // ★ 真的换分辨率（如手机旋转）时，旧分辨率的 GOP 已无法解码，直接清掉
            if (resChanged) {
                synchronized (mGopFrames) {
                    mGopFrames.clear();
                    mGopBytes = 0;
                }
                Log.i(TAG, "分辨率变化 → 清空 GOP 缓存，等新分辨率的关键帧");
            }
        }

        mVideoPacketCount++;
        if (mVideoPacketCount == 1 || mVideoPacketCount % 30 == 0) {
            Log.i(TAG, "onRecvVideoData #" + mVideoPacketCount + " nalType=" + nalType
                    + " len=" + (nal == null ? -1 : nal.length)
                    + " player=" + (mVideoPlayer != null));
        }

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
                    // ★ 必须显式指定 GPlayer —— 隐式 action 在 manifest 里没有 intent-filter，
                    //   会抛 ActivityNotFoundException 导致镜像第一帧拉不起界面
                    android.content.Intent intent = new android.content.Intent(mContext, GPlayer.class);
                    intent.setAction(mFirstFrameIntentAction);
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    mContext.startActivity(intent);
                    Log.i(TAG, "First frame → launched GPlayer");
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to launch GPlayer on first frame", t);
                }
            }
        }

        NALPacket p = new NALPacket();
        p.nalData = nal;
        p.nalType = nalType;
        p.pts = pts;
        p.width = width;
        p.height = height;

        // ★ 维护 GOP：新 IDR 到来就重置缓存，否则追加。任何新建的 VideoPlayer
        //   都靠这份缓存从头回放，才能在不重发关键帧的情况下继续出画面
        boolean isIdr = (nal != null && nal.length > 4 && (nal[4] & 0x1F) == 5);
        boolean isSpsPps = (nal != null && nal.length > 4 && (nal[4] & 0x1F) == 7);
        if (!isSpsPps) {
            synchronized (mGopFrames) {
                if (isIdr) {
                    mGopFrames.clear();
                    mGopBytes = 0;
                }
                // 超出上限后不再追加，保住这份从 IDR 起的连续码流
                if (mGopBytes <= MAX_GOP_BYTES && mGopFrames.size() < MAX_GOP_FRAMES) {
                    mGopFrames.addLast(p);
                    mGopBytes += (nal == null ? 0 : nal.length);
                }
            }
        }

        if (mVideoPlayer != null) {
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

    /** ★ native POST /play 回调 —— AirPlay Video（应用内投视频）直接交给 GPlayer 拉 URL */
    public void onAirPlayPlay(String contentLocation, float startPosition) {
        Log.i(TAG, "onAirPlayPlay: " + contentLocation + ", startPos=" + startPosition);
        if (mContext == null || contentLocation == null) {
            Log.w(TAG, "onAirPlayPlay ignored — context/url null");
            return;
        }
        try {
            android.content.Intent intent = new android.content.Intent(mContext, GPlayer.class);
            intent.setAction(AirPlayService.ACTION_AIRPLAY_VIDEO);
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
            intent.putExtra("playURI", contentLocation);
            intent.putExtra("airplay_start_pos", startPosition);
            mContext.startActivity(intent);
            Log.i(TAG, "AirPlay Video → GPlayer launched");
        } catch (Throwable t) {
            Log.e(TAG, "onAirPlayPlay failed to launch GPlayer", t);
        }
    }

    /** ★ native /scrub /rate /stop 回调 —— 转成广播交给 GPlayer */
    public void onAirPlayControl(int action, float value) {
        Log.i(TAG, "onAirPlayControl action=" + action + " value=" + value);
        if (mContext == null) return;
        String act;
        switch (action) {
            case 0:
            case 1:
                act = "com.zxt.dlna.dmp.AirPlay.RATE";
                break;
            case 2:
                act = "com.zxt.dlna.dmp.AirPlay.STOP";
                break;
            case 3:
                act = "com.zxt.dlna.dmp.AirPlay.SCRUB";
                break;
            default:
                return;
        }
        try {
            android.content.Intent i = new android.content.Intent(act);
            if (action == 0 || action == 1) {
                i.putExtra("rate", action == 0 ? 0f : 1f);
            } else if (action == 3) {
                i.putExtra("position", (double) value);
            }
            mContext.sendBroadcast(i);
        } catch (Throwable t) {
            Log.e(TAG, "onAirPlayControl broadcast failed", t);
        }
    }

    // ============ Surface 生命周期 ============

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.i(TAG, "surfaceCreated");
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // ★ 同一个 Surface 只是 View 尺寸变了（GPlayer 调整镜像宽高比会触发），
        //   绝不能重建解码器 —— 重建后 iOS 不会再发关键帧，画面直接黑屏
        if (mVideoPlayer != null && holder == mPlayerHolder) {
            Log.i(TAG, "surfaceChanged " + width + "x" + height + " → same surface, keep VideoPlayer");
            return;
        }
        Log.i(TAG, "surfaceChanged → create VideoPlayer, surface=" + holder.getSurface());
        if (mVideoPlayer != null) {
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }
        mPlayerHolder = holder;
        VideoPlayer player = new VideoPlayer(holder.getSurface());

        // ★ 补发缓存的 SPS/PPS：否则 VideoPlayer 永远不 configure MediaCodec → 黑屏
        if (mCachedSpsPps != null) {
            Log.i(TAG, "surfaceChanged → replay cached SPS/PPS len=" + mCachedSpsPps.length
                    + " size=" + mCachedSpsWidth + "x" + mCachedSpsHeight);
            NALPacket p = new NALPacket();
            p.nalData = mCachedSpsPps;
            p.nalType = 7;
            p.pts = mCachedSpsPts;
            p.width = mCachedSpsWidth;
            p.height = mCachedSpsHeight;
            player.addPacker(p);
        }

        // ★ 再把 GOP（从最近 IDR 起的整段码流）按顺序回放：
        //   关键帧不能丢，否则解码器只收到 P 帧永远不出画面。
        //   回放期间持有 GOP 锁，保证原生线程不会把新帧插到关键帧前面
        int replayed = 0;
        synchronized (mGopFrames) {
            for (NALPacket f : mGopFrames) {
                player.addPacker(f);
                replayed++;
            }
            mVideoPlayer = player;
        }
        if (replayed > 0) {
            Log.i(TAG, "surfaceChanged → replayed " + replayed + " video packets from GOP");
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "surfaceDestroyed → stop VideoPlayer");
        if (mVideoPlayer != null) {
            mVideoPlayer.stopPlay();
            mVideoPlayer = null;
        }
        mPlayerHolder = null;
    }

    // ============ 完整停止 ============

    public synchronized void stopServer() {
        mStopped = true;
        Log.i(TAG, "stopServer begin, serverId=" + mServerId);

        if (mMirroringNotified && mConnectListener != null) {
            try { mConnectListener.onMirroringDisconnected(); } catch (Throwable ignore) {}
        }
        mMirroringNotified = false;
        mLastVideoTs = 0;
        if (mWatchHandler != null) {
            mWatchHandler.removeCallbacks(mIdleChecker);
            mWatchHandler = null;
        }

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

    /** 把 PlayerEngine 的真实进度和时长同步给 native /playback-info。 */
    public void updatePlaybackState(int positionMs, int durationMs) {
        long serverId = mServerId;
        if (serverId == 0) return;
        setPlaybackState(serverId,
                Math.max(0, positionMs) / 1000.0,
                durationMs > 0 ? durationMs / 1000.0 : 0.0);
    }

    // ============ JNI ============

    private native long start(String deviceName, byte[] hdAddr, int airplayPort);
    private native void stop(long serverId);
    private native int getPort(long serverId);
    private native void setPlaybackState(long serverId, double position, double duration);
}
