package com.zxt.dlna.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.util.Log;

import tv.danmaku.ijk.media.player.IjkLibLoader;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import tv.danmaku.ijk.media.player.IMediaPlayer;

import java.io.IOException;

/**
 * IjkPlayer 0.8.8 引擎实现
 * 基于 Bilibili 的 ffmpeg 移植，支持 RTMP / RTSP / HLS / HTTP-FLV 等几乎所有流媒体协议。
 * <p>
 * 优点：协议覆盖最广，RTMP/RTSP/FLV 等 ExoPlayer 不支持的场景都能处理。
 * 缺点：so 体积较大，部分机型硬解兼容性需要调参。
 */
public class IjkPlayerEngine implements PlayerEngine {

    private static final String TAG = "IjkPlayerEngine";

    private static boolean sLibInited = false;

    private final Context mContext;
    private IjkMediaPlayer mPlayer;
    private String mUri;
    private PlayerCallback mCallback;
    private SurfaceHolder mPendingHolder;  // ★ 保存 holder —— setDisplay 可能在 prepareAsync 之前被调

    public IjkPlayerEngine(Context context) {
        mContext = context.getApplicationContext();
        initNativeLibs();
    }

    /** 首次调用时初始化 IjkPlayer native 库 */
    private synchronized void initNativeLibs() {
        if (sLibInited) return;
        try {
            IjkMediaPlayer.loadLibrariesOnce(null);
            IjkMediaPlayer.native_profileBegin("libijkplayer.so");
            sLibInited = true;
            Log.i(TAG, "IjkPlayer native libs loaded");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to load IjkPlayer native libs", t);
        }
    }

    @Override
    public EngineType getType() {
        return EngineType.IJKPLAYER;
    }

    @Override
    public void setPlayerCallback(PlayerCallback callback) {
        mCallback = callback;
    }

    @Override
    public void setDataSource(String uri) {
        mUri = uri;
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        mPendingHolder = holder;
        if (mPlayer != null && holder != null) {
            // IjkMediaPlayer 需要同时 setDisplay(SurfaceHolder) + setSurface(Surface)
            mPlayer.setDisplay(holder);
            Surface surface = holder.getSurface();
            if (surface != null) {
                mPlayer.setSurface(surface);
            }
            Log.i(TAG, "setDisplay OK");
        } else {
            Log.i(TAG, "setDisplay deferred (player=" + (mPlayer != null) + ", holder=" + (holder != null) + ")");
        }
    }

    /** 内部：把 pending holder 绑到刚创建好的 mPlayer 上 */
    private void applyPendingDisplay() {
        if (mPendingHolder != null && mPlayer != null) {
            mPlayer.setDisplay(mPendingHolder);
            Surface surface = mPendingHolder.getSurface();
            if (surface != null) {
                mPlayer.setSurface(surface);
            }
            Log.i(TAG, "applyPendingDisplay OK");
        }
    }

    @Override
    public void prepareAsync() {
        if (mUri == null) {
            if (mCallback != null) {
                mCallback.onError("DataSource URI is null");
            }
            return;
        }

        try {
            mPlayer = new IjkMediaPlayer();

            // ★ 关键：mPlayer 刚创建完就绑 Surface（如果之前 setDisplay 已被调用）
            applyPendingDisplay();

            // ★ 硬解优化：强制所有视频编码尝试硬解（包括 HEVC/MPEG4/MPEG2）
            // S905X 硬解器: OMX.amlogic.avc.decoder.awesome + hevc.decoder.awesome
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-mpeg4", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-mpeg2", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 1);
            // ★ 软解兜底：硬解失败再走 FFmpeg，减少 CPU 负载
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48);
            // ★ 直播 HLS 容错：切片加载失败自动恢复 + 断线重连
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "hls-live-recoverable-loading", 1);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "hls_max_cache", 5);        // 只缓存 5 个切片（直播不要大缓存）
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "hls_persistent_http", 1);   // 保持 HTTP 连接
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1);             // 断线重连
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_delay_max", 3);    // 最大重连延迟 3s
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 1024 * 1024);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "min-frames", 60);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-range-support", 0);
            // ★ 直播快速起播：减少 probesize 和 analyzeduration
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 1024 * 10);
            mPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 200 * 1000);  // 0.2s

            // 事件回调
            mPlayer.setOnPreparedListener(new IMediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(IMediaPlayer mp) {
                    if (mCallback != null) {
                        mCallback.onPrepared();
                    }
                    // IjkPlayer prepared 后不会自动 start，需要显式调用
                    mp.start();
                }
            });

            mPlayer.setOnCompletionListener(new IMediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(IMediaPlayer mp) {
                    if (mCallback != null) {
                        mCallback.onCompletion();
                    }
                }
            });

            mPlayer.setOnErrorListener(new IMediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(IMediaPlayer mp, int what, int extra) {
                    Log.e(TAG, "onError what=" + what + " extra=" + extra);
                    if (mCallback != null) {
                        mCallback.onError("IjkPlayer error: what=" + what + " extra=" + extra);
                    }
                    return true;
                }
            });

            mPlayer.setOnInfoListener(new IMediaPlayer.OnInfoListener() {
                @Override
                public boolean onInfo(IMediaPlayer mp, int what, int extra) {
                    if (mCallback != null) {
                        mCallback.onInfo(what, extra);
                    }
                    return false;
                }
            });

            mPlayer.setOnVideoSizeChangedListener(new IMediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(IMediaPlayer mp, int width, int height,
                                                int sarNum, int sarDen) {
                    if (mCallback != null) {
                        mCallback.onVideoSizeChanged(width, height);
                    }
                }
            });

            mPlayer.setDataSource(mUri);
            mPlayer.prepareAsync();

        } catch (IOException e) {
            Log.e(TAG, "prepareAsync IOException", e);
            if (mCallback != null) {
                mCallback.onError(e.getMessage());
            }
        } catch (Throwable t) {
            Log.e(TAG, "prepareAsync error", t);
            if (mCallback != null) {
                mCallback.onError(t.getMessage());
            }
        }
    }

    @Override
    public void start() {
        if (mPlayer != null) {
            mPlayer.start();
            // ★ IjkPlayer.isPlaying() 状态更新有延迟 —— post delayed 通知上层刷新按钮
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (mCallback != null) mCallback.onPlaybackStateChanged(isPlaying());
            }, 100);
        }
    }

    @Override
    public void pause() {
        if (mPlayer != null) {
            mPlayer.pause();
            if (mCallback != null) mCallback.onPlaybackStateChanged(false);
        }
    }

    @Override
    public void stop() {
        if (mPlayer != null) {
            try {
                mPlayer.stop();
            } catch (Throwable t) {
                Log.w(TAG, "stop error", t);
            }
        }
    }

    @Override
    public void release() {
        if (mPlayer != null) {
            try {
                mPlayer.release();
            } catch (Throwable t) {
                Log.w(TAG, "release error", t);
            }
            mPlayer = null;
        }
    }

    @Override
    public boolean isPlaying() {
        return mPlayer != null && mPlayer.isPlaying();
    }

    @Override
    public int getCurrentPosition() {
        return mPlayer != null ? (int) mPlayer.getCurrentPosition() : 0;
    }

    @Override
    public int getDuration() {
        return mPlayer != null ? (int) mPlayer.getDuration() : 0;
    }

    @Override
    public void seekTo(int msec) {
        if (mPlayer != null) {
            mPlayer.seekTo(msec);
        }
    }

    @Override
    public void setVolume(float left, float right) {
        if (mPlayer != null) {
            mPlayer.setVolume(left, right);
        }
    }

    @Override
    public void setMute(boolean mute) {
        if (mPlayer != null) {
            if (mute) {
                mPlayer.setVolume(0f, 0f);
            } else {
                mPlayer.setVolume(1f, 1f);
            }
        }
    }

    @Override
    public int getVideoWidth() {
        return mPlayer != null ? mPlayer.getVideoWidth() : 0;
    }

    @Override
    public int getVideoHeight() {
        return mPlayer != null ? mPlayer.getVideoHeight() : 0;
    }
}
