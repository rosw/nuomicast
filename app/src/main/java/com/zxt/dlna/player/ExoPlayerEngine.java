package com.zxt.dlna.player;

import android.content.Context;
import android.net.Uri;
import android.view.SurfaceHolder;
import android.util.Log;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.DefaultRenderersFactory;
import com.google.android.exoplayer2.ExoPlaybackException;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.ExoPlayerFactory;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.SimpleExoPlayer;
import com.google.android.exoplayer2.Timeline;
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory;
import com.google.android.exoplayer2.source.ExtractorMediaSource;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.source.TrackGroupArray;
import com.google.android.exoplayer2.source.hls.HlsMediaSource;
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;
import com.google.android.exoplayer2.trackselection.TrackSelectionArray;
import com.google.android.exoplayer2.upstream.DefaultDataSourceFactory;
import com.google.android.exoplayer2.util.Util;

/**
 * ExoPlayer 2.9.6 引擎实现
 * 支持 HLS (.m3u8) / DASH (.mpd) / SmoothStreaming / 普通 HTTP/RTSP/本地文件
 * 对于 Android 4.1+ 老设备，优先使用 ExtractorMediaSource + HlsMediaSource
 * <p>
 * 优点：HLS 支持完备，延迟低，DLNA 咪咕/优酷 HLS 推流首选。
 * 缺点：RTMP 不支持 (交给 IjkPlayer)，部分老旧编解码格式可能不兼容。
 */
public class ExoPlayerEngine implements PlayerEngine {

    private static final String TAG = "ExoPlayerEngine";
    private static final String USER_AGENT = "DroidDLNA/ExoPlayer";

    private final Context mContext;
    private SimpleExoPlayer mPlayer;
    private String mUri;
    private PlayerCallback mCallback;
    private boolean mPrepared;

    public ExoPlayerEngine(Context context) {
        mContext = context.getApplicationContext();
    }

    @Override
    public EngineType getType() {
        return EngineType.EXOPLAYER;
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
        if (mPlayer != null) {
            mPlayer.setVideoSurfaceHolder(holder);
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
            // 1. 创建 SimpleExoPlayer 实例
            mPlayer = ExoPlayerFactory.newSimpleInstance(
                    mContext,
                    new DefaultRenderersFactory(mContext),
                    new DefaultTrackSelector(),
                    new DefaultLoadControl()
            );

            // 2. 注册事件监听
            mPlayer.addListener(new ExoPlayer.EventListener() {
                @Override
                public void onTimelineChanged(Timeline timeline, Object manifest, int reason) {}

                @Override
                public void onTracksChanged(TrackGroupArray trackGroups, TrackSelectionArray trackSelections) {}

                @Override
                public void onLoadingChanged(boolean isLoading) {}

                @Override
                public void onPlayerStateChanged(boolean playWhenReady, int playbackState) {
                    if (playbackState == ExoPlayer.STATE_READY && playWhenReady && !mPrepared) {
                        mPrepared = true;
                        if (mCallback != null) {
                            mCallback.onPrepared();
                        }
                    } else if (playbackState == ExoPlayer.STATE_ENDED) {
                        if (mCallback != null) {
                            mCallback.onCompletion();
                        }
                    } else if (playbackState == ExoPlayer.STATE_IDLE) {
                        // 忽略 IDLE (还没 prepare)
                    } else if (playbackState == ExoPlayer.STATE_BUFFERING) {
                        if (mCallback != null) {
                            mCallback.onInfo(ExoPlayer.STATE_BUFFERING, 0);
                        }
                    }
                }

                @Override
                public void onPlayerError(ExoPlaybackException error) {
                    Log.e(TAG, "onPlayerError", error);
                    if (mCallback != null) {
                        mCallback.onError(error.getMessage());
                    }
                }

                @Override
                public void onPositionDiscontinuity(int reason) {}

                @Override
                public void onPlaybackParametersChanged(PlaybackParameters playbackParameters) {}

                @Override
                public void onSeekProcessed() {}
            });

            // 3. 视频尺寸监听
            mPlayer.addVideoListener(new SimpleExoPlayer.VideoListener() {
                @Override
                public void onVideoSizeChanged(int width, int height, int unappliedRotationDegrees, float pixelWidthHeightRatio) {
                    if (mCallback != null) {
                        mCallback.onVideoSizeChanged(width, height);
                    }
                }

                @Override
                public void onRenderedFirstFrame() {}
            });

            // 4. 构建 MediaSource
            MediaSource mediaSource = buildMediaSource(mUri);
            if (mediaSource == null) {
                releasePlayer();
                if (mCallback != null) {
                    mCallback.onError("Unsupported URI: " + mUri);
                }
                return;
            }

            mPlayer.prepare(mediaSource);
            // 注意：prepare() 之后需要显式调用 setPlayWhenReady(true) 才会开始播放
            mPlayer.setPlayWhenReady(true);

        } catch (Exception e) {
            Log.e(TAG, "prepareAsync error", e);
            if (mCallback != null) {
                mCallback.onError(e.getMessage());
            }
        }
    }

    /** 按 URI 类型构建 MediaSource */
    private MediaSource buildMediaSource(String uri) {
        Uri parsed = Uri.parse(uri);
        String lower = uri.toLowerCase();

        DefaultDataSourceFactory dataSourceFactory = new DefaultDataSourceFactory(
                mContext, Util.getUserAgent(mContext, USER_AGENT)
        );

        // HLS
        if (lower.endsWith(".m3u8") || lower.contains(".m3u8")) {
            return new HlsMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(parsed);
        }

        // DASH
        if (lower.endsWith(".mpd") || lower.contains(".mpd")) {
            // DashMediaSource 在 exoplayer-dash 模块里，这里暂时 fallback 到 ExtractorMediaSource
            // 需要的话可以引入 exoplayer-dash aar
            return new ExtractorMediaSource.Factory(dataSourceFactory)
                    .setExtractorsFactory(new DefaultExtractorsFactory())
                    .createMediaSource(parsed);
        }

        // RTSP
        if (lower.startsWith("rtsp://") || lower.startsWith("rtsps://")) {
            // ExoPlayer 2.9.6 不直接支持 RTSP，交给 IjkPlayer 兜底
            return null;
        }

        // 默认 ExtractorMediaSource (HTTP, FILE, 其他)
        return new ExtractorMediaSource.Factory(dataSourceFactory)
                .setExtractorsFactory(new DefaultExtractorsFactory())
                .createMediaSource(parsed);
    }

    @Override
    public void start() {
        if (mPlayer != null) {
            mPlayer.setPlayWhenReady(true);
        }
    }

    @Override
    public void pause() {
        if (mPlayer != null) {
            mPlayer.setPlayWhenReady(false);
        }
    }

    @Override
    public void stop() {
        if (mPlayer != null) {
            mPlayer.stop();
            mPlayer.clearVideoSurface();
            mPrepared = false;
        }
    }

    @Override
    public void release() {
        releasePlayer();
    }

    private void releasePlayer() {
        if (mPlayer != null) {
            mPlayer.release();
            mPlayer = null;
        }
        mPrepared = false;
    }

    @Override
    public boolean isPlaying() {
        return mPlayer != null && mPlayer.getPlayWhenReady()
                && mPlayer.getPlaybackState() == ExoPlayer.STATE_READY;
    }

    @Override
    public int getCurrentPosition() {
        return mPlayer != null ? (int) mPlayer.getCurrentPosition() : 0;
    }

    @Override
    public int getDuration() {
        if (mPlayer == null) return 0;
        long d = mPlayer.getDuration();
        return d == C.TIME_UNSET ? 0 : (int) d;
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
            mPlayer.setVolume(left);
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
        return mPlayer != null ? mPlayer.getVideoFormat() != null ? mPlayer.getVideoFormat().width : 0 : 0;
    }

    @Override
    public int getVideoHeight() {
        return mPlayer != null ? mPlayer.getVideoFormat() != null ? mPlayer.getVideoFormat().height : 0 : 0;
    }
}
