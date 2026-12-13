package com.zxt.dlna.player;

import android.view.SurfaceHolder;

/**
 * 播放器引擎接口 - 统一 ExoPlayer / IjkPlayer / Native MediaPlayer 的调用
 * 所有播放器内核都实现此接口，上层 GPlayer 通过 PlayerEngineFactory 获取实例。
 */
public interface PlayerEngine {

    /** 播放器引擎类型 */
    enum EngineType {
        EXOPLAYER,      // ExoPlayer 2.9.6 (HLS/DASH/SmoothStreaming 默认首选)
        IJKPLAYER,      // IjkPlayer 0.8.8 (RTMP/RTSP/HLS 全协议支持)
        NATIVE          // Android 原生 MediaPlayer (兜底)
    }

    /** 播放状态回调 */
    interface PlayerCallback {
        void onPrepared();
        void onCompletion();
        void onError(String message);
        void onInfo(int what, int extra);
        void onVideoSizeChanged(int width, int height);
        /** 播放/暂停状态变化 —— 引擎异步通知上层刷新 UI 按钮 */
        void onPlaybackStateChanged(boolean isPlaying);
    }

    /** 返回引擎类型标识 */
    EngineType getType();

    /** 设置数据源 URI (HTTP/RTMP/RTSP/HLS 文件路径等) */
    void setDataSource(String uri);

    /** 绑定渲染输出 Surface */
    void setDisplay(SurfaceHolder holder);

    /** 准备播放 (异步) */
    void prepareAsync();

    /** 开始播放 */
    void start();

    /** 暂停 */
    void pause();

    /** 停止并释放资源 */
    void stop();

    /** 释放所有资源 */
    void release();

    /** 是否正在播放 */
    boolean isPlaying();

    /** 获取当前位置 (ms) */
    int getCurrentPosition();

    /** 获取总时长 (ms) */
    int getDuration();

    /** 跳转 (ms) */
    void seekTo(int msec);

    /** 设置音量 0.0 - 1.0 */
    void setVolume(float left, float right);

    /** 设置静音 */
    void setMute(boolean mute);

    /** 获取视频尺寸 - 宽 */
    int getVideoWidth();

    /** 获取视频尺寸 - 高 */
    int getVideoHeight();

    /** 设置回调监听 */
    void setPlayerCallback(PlayerCallback callback);
}
