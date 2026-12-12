package com.zxt.dlna.player;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

/**
 * 播放器引擎工厂 - 根据 URI 协议 / 用户偏好 / 运行时能力 选择最合适的内核。
 *
 * 选择策略（优先级从高到低）：
 *   1. 显式指定 ENGINE_PREF (ENGINE_EXOPLAYER / ENGINE_IJKPLAYER / ENGINE_NATIVE)
 *   2. 根据 URI 协议自动匹配：
 *      - HLS (.m3u8) / DASH (.mpd) / SmoothStreaming -> ExoPlayer
 *      - RTMP / RTSP / 无法识别的流媒体协议          -> IjkPlayer
 *      - 普通 http(s) / file                          -> ExoPlayer > Native
 *   3. 默认兜底 ExoPlayer (支持最广)
 *
 * 调用方式:
 *   PlayerEngine engine = PlayerEngineFactory.create(context, uri, null);
 *   engine.setPlayerCallback(callback);
 *   engine.setDisplay(surfaceHolder);
 *   engine.setDataSource(uri);
 *   engine.prepareAsync();
 */
public class PlayerEngineFactory {

    private static final String TAG = "PlayerEngineFactory";

    /** 强制使用某个引擎 (可选, 不设置则自动选择) */
    public static final String ENGINE_PREF = "player_engine_pref";

    /** 引擎名称常量 */
    public static final String ENGINE_EXOPLAYER = "exoplayer";
    public static final String ENGINE_IJKPLAYER = "ijkplayer";
    public static final String ENGINE_NATIVE = "native";

    /**
     * 创建播放器引擎
     *
     * @param context  Application/Activity context
     * @param uri      待播放的媒体 URI (用于协议判断)
     * @param prefEngine  预设引擎名称 (null = 自动选择)
     * @return 实现 PlayerEngine 的实例
     */
    public static PlayerEngine create(Context context, String uri, String prefEngine) {
        // 1. 显式指定
        if (!TextUtils.isEmpty(prefEngine)) {
            PlayerEngine engine = createByName(context, prefEngine);
            if (engine != null) {
                Log.i(TAG, "Use explicit engine: " + prefEngine);
                return engine;
            }
            Log.w(TAG, "Unknown engine '" + prefEngine + "', fallback to auto");
        }

        // 2. 按 URI 协议自动选择
        PlayerEngine auto = createByUri(context, uri);
        Log.i(TAG, "Auto-selected engine " + auto.getType() + " for URI: " + uri);
        return auto;
    }

    /** 按名称创建 */
    private static PlayerEngine createByName(Context context, String name) {
        switch (name) {
            case ENGINE_EXOPLAYER:
                return new ExoPlayerEngine(context);
            case ENGINE_IJKPLAYER:
                return new IjkPlayerEngine(context);
            case ENGINE_NATIVE:
                return new NativePlayerEngine(context);
            default:
                return null;
        }
    }

    /** 按 URI 协议智能选择 */
    private static PlayerEngine createByUri(Context context, String uri) {
        if (TextUtils.isEmpty(uri)) {
            return new ExoPlayerEngine(context);
        }

        String lower = uri.toLowerCase();

        // HLS / DASH / SmoothStreaming -> ExoPlayer
        if (lower.endsWith(".m3u8") || lower.contains(".m3u8")) {
            return new ExoPlayerEngine(context);
        }
        if (lower.endsWith(".mpd") || lower.contains(".mpd")) {
            return new ExoPlayerEngine(context);
        }
        if (lower.contains("/manifest") && lower.contains("smooth")) {
            return new ExoPlayerEngine(context);
        }

        // RTMP / RTSP -> IjkPlayer
        if (lower.startsWith("rtmp://") || lower.startsWith("rtsp://") || lower.startsWith("rtsps://")) {
            return new IjkPlayerEngine(context);
        }

        // 默认 HTTP/HTTPS/FILE 优先 ExoPlayer
        return new ExoPlayerEngine(context);
    }
}
