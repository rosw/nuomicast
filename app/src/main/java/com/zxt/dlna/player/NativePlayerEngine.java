package com.zxt.dlna.player;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceHolder;
import android.util.Log;

import java.io.IOException;

/**
 * Android 原生 MediaPlayer 引擎实现（兜底）
 * 基于系统自带 MediaPlayer，无额外依赖。
 * <p>
 * 优点：零依赖，兼容性最好（所有 Android 版本都有）。
 * 缺点：协议支持有限（不支持 RTMP/RTSP/FLV），HLS 支持依赖 ROM 实现。
 */
public class NativePlayerEngine implements PlayerEngine {

    private static final String TAG = "NativePlayerEngine";

    private final Context mContext;
    private MediaPlayer mPlayer;
    private String mUri;
    private PlayerCallback mCallback;
    private SurfaceHolder mPendingHolder;

    public NativePlayerEngine(Context context) {
        mContext = context.getApplicationContext();
    }

    @Override
    public EngineType getType() {
        return EngineType.NATIVE;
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
            mPlayer.setDisplay(holder);
        }
    }

    private void applyPendingDisplay() {
        if (mPendingHolder != null && mPlayer != null) {
            mPlayer.setDisplay(mPendingHolder);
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
            mPlayer = new MediaPlayer();

            // ★ 关键：mPlayer 刚创建完就绑 Surface（如果之前 setDisplay 已被调用）
            applyPendingDisplay();

            mPlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    if (mCallback != null) {
                        mCallback.onPrepared();
                    }
                    mp.start();
                }
            });

            mPlayer.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    if (mCallback != null) {
                        mCallback.onCompletion();
                    }
                }
            });

            mPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    Log.e(TAG, "onError what=" + what + " extra=" + extra);
                    if (mCallback != null) {
                        mCallback.onError("NativeMediaPlayer error: what=" + what + " extra=" + extra);
                    }
                    return false;
                }
            });

            mPlayer.setOnInfoListener(new MediaPlayer.OnInfoListener() {
                @Override
                public boolean onInfo(MediaPlayer mp, int what, int extra) {
                    if (mCallback != null) {
                        mCallback.onInfo(what, extra);
                    }
                    return false;
                }
            });

            mPlayer.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(MediaPlayer mp, int width, int height) {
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
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "prepareAsync IllegalArgumentException", e);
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
            // ★ MediaPlayer.isPlaying() 状态更新有延迟 —— post delayed 通知上层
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
            mPlayer.stop();
        }
    }

    @Override
    public void release() {
        if (mPlayer != null) {
            mPlayer.release();
            mPlayer = null;
        }
    }

    @Override
    public boolean isPlaying() {
        return mPlayer != null && mPlayer.isPlaying();
    }

    @Override
    public int getCurrentPosition() {
        return mPlayer != null ? mPlayer.getCurrentPosition() : 0;
    }

    @Override
    public int getDuration() {
        return mPlayer != null ? mPlayer.getDuration() : 0;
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
