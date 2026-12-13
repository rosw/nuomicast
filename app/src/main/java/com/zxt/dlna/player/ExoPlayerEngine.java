package com.zxt.dlna.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceHolder;
import android.util.Log;

import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.DefaultRenderersFactory;
import com.google.android.exoplayer2.LoadControl;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.SimpleExoPlayer;
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;
import com.google.android.exoplayer2.upstream.DefaultDataSource;

import com.zxt.dlna.player.exo.ExoMediaSourceHelper;
import com.zxt.dlna.util.SimpleLogger;

/**
 * ExoPlayer 2.19.1 实现 - 默认首选引擎
 *
 * 容错链（抄 tvboxosc）：
 *   ✅ HLS TS sync 容错 — ResyncHlsExtractorFactory (16 次连续 sync 错误才放弃)
 *   ✅ HLS 切片快速重试 — HlsErrorHandlingPolicy (500ms retry delay)
 *   ✅ 容器解析失败 → 自动 retryAsHls() 换 HLS 格式重试一次
 *   ✅ 静默黑屏 3s watchdog — onRenderedFirstFrame 未到 → onError → 触发 GPlayer fallback
 *
 * 2.19.1 新特性（对比 2.9.6）：
 *   ✅ setEnableDecoderFallback(true) — 硬解码失败自动软解码
 *   ✅ ffmpeg 扩展 (org.jellyfin.exoplayer) — 覆盖 H.265/HEVC/AV1 等老电视不支持的格式
 *   ✅ extension-rtmp / exoplayer-rtsp — RTMP/RTSP 原生支持
 */
public class ExoPlayerEngine implements PlayerEngine {

    private static final String TAG = "ExoPlayerEngine";
    /** STATE_READY 后多少秒没渲染出第一帧就算静默黑屏 */
    private static final int FIRST_FRAME_TIMEOUT_MS = 8000;

    private final Context mContext;
    private SimpleExoPlayer mPlayer;
    private String mUri;
    private PlayerCallback mCallback;
    private boolean mPrepared;
    // 记住 SurfaceHolder —— 可能在 prepareAsync 之前就 setDisplay 了
    private SurfaceHolder mPendingHolder;

    // ★ tvboxosc 风格容错
    private ExoMediaSourceHelper mMediaSourceHelper;
    private boolean mRetriedAsHls;

    // 静默黑屏检测
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private boolean mVideoFrameRendered;
    private int mVideoWidth;
    private int mVideoHeight;
    private int mWatchdogRetries;
    private final Runnable mBlackScreenCheck = new Runnable() {
        @Override
        public void run() {
            if (mVideoFrameRendered || mPlayer == null) return;
            if (mPlayer.getPlaybackState() != Player.STATE_READY) return;

            // 视频轨还没选出来（直播首片/主播放列表解析中）→ 继续等，不能当成黑屏降级
            if (mPlayer.getVideoFormat() == null) {
                if (mWatchdogRetries < 3) {
                    mWatchdogRetries++;
                    Log.w(TAG, "watchdog: 视频轨尚未选出，继续等待(" + mWatchdogRetries
                            + "/3) " + FIRST_FRAME_TIMEOUT_MS + "ms");
                    mMainHandler.postDelayed(this, FIRST_FRAME_TIMEOUT_MS);
                } else {
                    Log.w(TAG, "watchdog: 长时间无视频轨，判定为音频流/解析失败，不降级");
                }
                return;
            }

            Log.e(TAG, "静默黑屏！视频轨已就绪(" + mPlayer.getVideoFormat().sampleMimeType
                    + ") 但 " + FIRST_FRAME_TIMEOUT_MS + "ms 内无首帧");
            if (mCallback != null) {
                mCallback.onError("Silent black screen: video track ready but no frame after "
                        + FIRST_FRAME_TIMEOUT_MS + "ms");
            }
        }
    };

    public ExoPlayerEngine(Context context) {
        mContext = context.getApplicationContext();
        mMediaSourceHelper = ExoMediaSourceHelper.getInstance(mContext);
        logFfmpegStatus();
    }

    /**
     * ★ 运行时检查 ffmpeg 扩展是否真的能被加载：
     *   注意：Jellyfin fork 的 ffmpeg 扩展只做音频软解（FfmpegAudioDecoder），
     *        视频硬解失败 → 引擎 fallback 到 IjkPlayer（全软解）。
     *        Google 原版 ffmpeg 扩展才有 FfmpegVideoDecoder。
     */
    private void logFfmpegStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("┌─── ffmpeg 扩展加载检查 ───");

        // 检测类（两个包名都试）
        String[] candidates = {
                "com.google.android.exoplayer2.ext.ffmpeg.FfmpegAudioDecoder",
                "com.google.android.exoplayer2.ext.ffmpeg.FfmpegAudioRenderer",
        };
        for (String cls : candidates) {
            boolean found = false;
            try {
                Class.forName(cls);
                found = true;
            } catch (ClassNotFoundException ignored) {}
            sb.append("\n│ ").append(cls.substring(cls.lastIndexOf('.') + 1))
                    .append(": ").append(found ? "✅ 找到" : "❌ 未找到");
        }

        // native .so
        try {
            System.loadLibrary("ffmpegJNI");
            sb.append("\n│ libffmpegJNI.so:    ✅ 加载成功");
        } catch (UnsatisfiedLinkError e) {
            sb.append("\n│ libffmpegJNI.so:    ❌ ").append(e.getMessage());
        } catch (Throwable t) {
            sb.append("\n│ libffmpegJNI.so:    ❌ ").append(t.getMessage());
        }

        sb.append("\n│ 说明：Jellyfin fork 仅音频软解，视频硬解失败 → fallback 到 IjkPlayer");
        sb.append("\n└──────────────────────────");
        Log.i(TAG, sb.toString());
        SimpleLogger.get(mContext).i(TAG, sb.toString());
    }

    @Override
    public EngineType getType() {
        return EngineType.EXOPLAYER;
    }

    @Override
    public void setPlayerCallback(PlayerCallback callback) {
        this.mCallback = callback;
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        mPendingHolder = holder;
        if (mPlayer != null && holder != null) {
            mPlayer.setVideoSurfaceHolder(holder);
        } else if (mPlayer != null) {
            mPlayer.clearVideoSurface();
        }
    }

    @Override
    public void setDataSource(String uri) {
        this.mUri = uri;
        this.mRetriedAsHls = false;  // 新源重置 retry 标志
    }

    @Override
    public void prepareAsync() {
        try {
            releasePlayer();

            // 每次起播重置首帧/看门狗状态
            mVideoFrameRendered = false;
            mWatchdogRetries = 0;
            mPrepared = false;

            // 1. 组件
            // ★ 注：Jellyfin ffmpeg 扩展只有音频 decoder，没有视频
            // 所以 EXTENSION_RENDERER_MODE 对视频没影响，PREFER 也会走 MediaCodec
            DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(mContext)
                    .setEnableDecoderFallback(true)
                    .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER);
            DefaultTrackSelector trackSelector = new DefaultTrackSelector(mContext);
            LoadControl loadControl = new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(15_000, 30_000, 1_000, 3_000)
                    .setTargetBufferBytes(32 * 1024 * 1024)
                    .build();

            // 2. 构建 Player
            // ★ 不能用 7 参数构造器：这个 fork 会对 BandwidthMeter/AnalyticsCollector
            //   做 checkNotNull，传 null 直接 NPE（ExoPlayer.java:639）。
            //   用 (Context, RenderersFactory) + setter，其余走框架默认值。
            mPlayer = new SimpleExoPlayer.Builder(mContext, renderersFactory)
                    .setTrackSelector(trackSelector)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(mContext))
                    .setLoadControl(loadControl)
                    .build();

            // 3. 绑定 SurfaceHolder (如果之前已 setDisplay)
            if (mPendingHolder != null) {
                mPlayer.setVideoSurfaceHolder(mPendingHolder);
            }

            // 4. 监听器
            mPlayer.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int playbackState) {
                    Log.d(TAG, "state: " + stateName(playbackState));
                    if (playbackState == Player.STATE_READY
                            && mPlayer.getPlayWhenReady() && !mPrepared) {
                        mPrepared = true;
                        // STATE_READY → 启动静默黑屏超时检测
                        // 注意：这里不能重置 mVideoFrameRendered —— 首帧可能早于 READY 到达，
                        // 重置会导致 watchdog 误判黑屏（重置统一放在 prepareAsync）
                        mMainHandler.removeCallbacks(mBlackScreenCheck);
                        com.google.android.exoplayer2.Format vf = mPlayer.getVideoFormat();
                        Log.d(TAG, "STATE_READY, videoFormat=" + (vf == null ? "null(尚未选轨)"
                                : vf.sampleMimeType + " " + vf.width + "x" + vf.height
                                  + " codecs=" + vf.codecs));
                        mMainHandler.postDelayed(mBlackScreenCheck, FIRST_FRAME_TIMEOUT_MS);
                        Log.d(TAG, "STATE_READY, start " + FIRST_FRAME_TIMEOUT_MS + "ms watchdog");
                        if (mCallback != null) {
                            mCallback.onPrepared();
                        }
                    } else if (playbackState == Player.STATE_ENDED) {
                        mMainHandler.removeCallbacks(mBlackScreenCheck);
                        if (mCallback != null) {
                            mCallback.onCompletion();
                        }
                    } else if (playbackState == Player.STATE_IDLE) {
                        mMainHandler.removeCallbacks(mBlackScreenCheck);
                    }
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    // ★ 详细日志：errorCode 含义 + cause + stacktrace —— 方便定位 Exo 为什么失败
                    String codeName = playbackExceptionCodeName(error.errorCode);
                    StringBuilder sb = new StringBuilder();
                    sb.append("\n┌─── ExoPlayer onPlayerError ───");
                    sb.append("\n│ errorCode: ").append(error.errorCode).append(" (").append(codeName).append(")");
                    sb.append("\n│ message:   ").append(error.getMessage());
                    sb.append("\n│ url:       ").append(mUri);
                    if (error.getCause() != null) {
                        sb.append("\n│ cause:     ").append(error.getCause().getClass().getName())
                          .append(": ").append(error.getCause().getMessage());
                        StackTraceElement[] st = error.getCause().getStackTrace();
                        if (st != null && st.length > 0) {
                            sb.append("\n│ stacktop:  ").append(st[0].toString());
                        }
                    }
                    sb.append("\n└────────────────────────────────");
                    Log.e(TAG, sb.toString());
                    SimpleLogger.get(mContext).e(TAG, sb.toString());

                    mMainHandler.removeCallbacks(mBlackScreenCheck);

                    // ★ tvboxosc 风格：容器解析失败 → retryAsHls() 自动换 HLS 重试一次
                    if (retryAsHls(error)) {
                        return;  // 已经换源重试，不往上抛
                    }

                    if (mCallback != null) {
                        mCallback.onError("ExoPlayer: [" + codeName + "] " + error.getMessage());
                    }
                }

                @Override
                public void onVideoSizeChanged(com.google.android.exoplayer2.video.VideoSize videoSize) {
                    mVideoWidth = videoSize.width;
                    mVideoHeight = videoSize.height;
                    Log.d(TAG, "videoSize: " + mVideoWidth + "x" + mVideoHeight);
                    if (mCallback != null) {
                        mCallback.onVideoSizeChanged(mVideoWidth, mVideoHeight);
                    }
                }

                @Override
                public void onRenderedFirstFrame() {
                    Log.d(TAG, "onRenderedFirstFrame ✅ 视频正常渲染");
                    mVideoFrameRendered = true;
                    mMainHandler.removeCallbacks(mBlackScreenCheck);
                }

                @Override
                public void onIsPlayingChanged(boolean isPlaying) {
                    // ★ 引擎异步状态回调 —— 上层 GPlayer 刷新播放/暂停按钮图标
                    Log.d(TAG, "onIsPlayingChanged: " + isPlaying);
                    if (mCallback != null) {
                        mCallback.onPlaybackStateChanged(isPlaying);
                    }
                }
            });

            // 5. ★ 构建 MediaSource —— 用 ExoMediaSourceHelper (带 HLS 容错链)
            MediaSource mediaSource = mMediaSourceHelper.getMediaSource(mUri);

            // 6. 准备 + 自动播放
            mPlayer.setMediaSource(mediaSource);
            mPlayer.prepare();
            mPlayer.setPlayWhenReady(true);

        } catch (Throwable t) {
            Log.e(TAG, "prepareAsync failed", t);
            if (mCallback != null) {
                mCallback.onError("ExoPlayer prepare failed: " + t.getMessage());
            }
        }
    }

    /**
     * tvboxosc retryAsHls —— 容器解析失败时自动换 HLS 格式重试一次。
     * 典型场景：服务端返回 m3u8 链接但没带扩展名，ProgressiveMediaSource 当普通 MP4 解析失败。
     */
    private boolean retryAsHls(PlaybackException error) {
        if (mRetriedAsHls || mPlayer == null || mUri == null) return false;
        if (!isParsingError(error)) return false;

        mRetriedAsHls = true;
        Log.i(TAG, "容器解析失败，自动 retryAsHls: " + mUri);
        SimpleLogger.get(mContext).w(TAG, "Auto retryAsHls triggered. uri=" + mUri);
        try {
            MediaSource hlsSource = mMediaSourceHelper.getHlsMediaSource(mUri, null);
            mPrepared = false;
            mVideoFrameRendered = false;
            mPlayer.setMediaSource(hlsSource);
            mPlayer.prepare();
            mPlayer.setPlayWhenReady(true);
            SimpleLogger.get(mContext).i(TAG, "retryAsHls success. waiting for first frame…");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "retryAsHls 也失败了", t);
            SimpleLogger.get(mContext).e(TAG, "retryAsHls failed: " + t.getMessage());
            return false;
        }
    }

    private boolean isParsingError(PlaybackException error) {
        int c = error.errorCode;
        return c == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || c == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                || c == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || c == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                || c == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED;
    }

    @Override
    public void start() {
        if (mPlayer != null) mPlayer.setPlayWhenReady(true);
    }

    @Override
    public void pause() {
        if (mPlayer != null) mPlayer.setPlayWhenReady(false);
    }

    @Override
    public void stop() {
        mMainHandler.removeCallbacks(mBlackScreenCheck);
        if (mPlayer != null) {
            mPlayer.stop();
            mPlayer.clearVideoSurface();
            mPrepared = false;
        }
    }

    @Override
    public void release() {
        mMainHandler.removeCallbacks(mBlackScreenCheck);
        releasePlayer();
    }

    private void releasePlayer() {
        mMainHandler.removeCallbacks(mBlackScreenCheck);
        if (mPlayer != null) {
            mPlayer.release();
            mPlayer = null;
        }
        mPrepared = false;
        mVideoFrameRendered = false;
        mRetriedAsHls = false;
    }

    /** PlaybackException errorCode 人类可读名称 —— 方便看 logcat */
    private static String playbackExceptionCodeName(int code) {
        switch (code) {
            case PlaybackException.ERROR_CODE_IO_UNSPECIFIED: return "IO_UNSPECIFIED";
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED: return "IO_NETWORK_CONNECTION_FAILED";
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT: return "IO_NETWORK_CONNECTION_TIMEOUT";
            case PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE: return "IO_INVALID_HTTP_CONTENT_TYPE";
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS: return "IO_BAD_HTTP_STATUS";
            case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND: return "IO_FILE_NOT_FOUND";
            case PlaybackException.ERROR_CODE_IO_NO_PERMISSION: return "IO_NO_PERMISSION";
            case PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE: return "IO_READ_POSITION_OUT_OF_RANGE";
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED: return "PARSING_CONTAINER_MALFORMED";
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED: return "PARSING_CONTAINER_UNSUPPORTED";
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED: return "PARSING_MANIFEST_MALFORMED";
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED: return "PARSING_MANIFEST_UNSUPPORTED";
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED: return "DECODER_INIT_FAILED";
            case PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED: return "DECODER_QUERY_FAILED";
            case PlaybackException.ERROR_CODE_DECODING_FAILED: return "DECODING_FAILED";
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES: return "DECODING_FORMAT_EXCEEDS_CAPABILITIES";
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED: return "DECODING_FORMAT_UNSUPPORTED";
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED: return "AUDIO_TRACK_INIT_FAILED";
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED: return "AUDIO_TRACK_WRITE_FAILED";
            case PlaybackException.ERROR_CODE_UNSPECIFIED: return "UNSPECIFIED";
            case PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK: return "FAILED_RUNTIME_CHECK";
            default: return "UNKNOWN_" + code;
        }
    }

    @Override
    public boolean isPlaying() {
        return mPlayer != null
                && mPlayer.getPlaybackState() == Player.STATE_READY
                && mPlayer.getPlayWhenReady();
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
        if (mPlayer != null) mPlayer.seekTo(msec);
    }

    @Override
    public void setVolume(float left, float right) {
        if (mPlayer != null) {
            mPlayer.setVolume((left + right) / 2f);
        }
    }

    @Override
    public void setMute(boolean mute) {
        if (mPlayer != null) {
            mPlayer.setVolume(mute ? 0f : 1f);
        }
    }

    @Override
    public int getVideoWidth() {
        return mVideoWidth;
    }

    @Override
    public int getVideoHeight() {
        return mVideoHeight;
    }

    private static String stateName(int state) {
        switch (state) {
            case Player.STATE_IDLE: return "IDLE";
            case Player.STATE_BUFFERING: return "BUFFERING";
            case Player.STATE_READY: return "READY";
            case Player.STATE_ENDED: return "ENDED";
            default: return "UNKNOWN(" + state + ")";
        }
    }
}
