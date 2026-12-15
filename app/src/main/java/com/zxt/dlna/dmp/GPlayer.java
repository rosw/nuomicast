package com.zxt.dlna.dmp;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.View.OnClickListener;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.SeekBar.OnSeekBarChangeListener;
import android.widget.TextView;
import android.widget.Toast;

import com.zxt.dlna.R;
import com.zxt.dlna.player.PlayerEngine;
import com.zxt.dlna.player.PlayerEngineFactory;
import com.zxt.dlna.util.Action;
import com.zxt.dlna.util.Utils;

/**
 * GPlayer - DLNA 投屏播放器 Activity
 *
 * 通过 PlayerEngineFactory 选择引擎（ExoPlayer / IjkPlayer / Native MediaPlayer），
 * 统一处理播放控制、UI 刷新、DLNA 广播命令等。
 *
 * 引擎选择策略：
 *   - HLS (.m3u8) / DASH (.mpd) -> ExoPlayer
 *   - RTMP / RTSP              -> IjkPlayer
 *   - 其他 HTTP/FILE            -> ExoPlayer (默认)
 */
public class GPlayer extends Activity implements
        SurfaceHolder.Callback,
        OnClickListener {

    private static final String LOGTAG = "GPlayer";

    // Handler 消息 ID
    private static final int MSG_PROGRESS_UPDATE   = 4001;
    private static final int MSG_BUFFERING          = 4002;
    private static final int MSG_PREPARED           = 4003;
    private static final int MSG_COMPLETION         = 4004;
    private static final int MSG_ERROR              = 4005;
    private static final int MSG_VOLUME_CHANGED     = 4006;
    private static final int MSG_HIDDEN_CONTROL     = 4007;
    private static final int MSG_RESET_BACK_COUNT   = 4008;

    Display currentDisplay;
    SurfaceView surfaceView;
    SurfaceHolder surfaceHolder;

    // ========== 引擎层（替换原 MediaPlayer） ==========
    PlayerEngine mPlayerEngine;

    public static MediaListener mMediaListener;

    int videoWidth = 0;
    int videoHeight = 0;
    boolean readyToPlay = false;
    boolean mSurfaceReady = false;
    /** Surface 销毁导致的暂停标志 —— 区别于用户主动暂停 */
    boolean mPausedBySurfaceDestroy = false;
    String playURI;
    private String mPrefEngine;   // 可选：用户指定引擎

    private AudioManager mAudioManager;
    private TextView mTextViewTime;
    private SeekBar mSeekBarProgress;
    private TextView mTextViewLength;
    private ImageButton mPauseButton;
    private ProgressBar mProgressBarPreparing;
    private TextView mTextProgress;
    private TextView mTextInfo;
    private RelativeLayout mBufferLayout;
    private LinearLayout mLayoutBottom;
    private RelativeLayout mLayoutTop;
    private TextView mVideoTitle;
    private Button mLeftButton;
    private Button mRightButton;
    private ImageView mSound;
    private SeekBar mSeekBarSound;
    private volatile boolean mCanSeek = true;
    private boolean isMute;
    private int mBackCount;
    private long mLastBackTime;

    // ========== 屏幕常亮 & 唤醒 ==========
    private PowerManager.WakeLock mScreenWakeLock;
    private PowerManager mPowerManager;
    private KeyguardManager mKeyguardManager;

    // ========== AirPlay Mirroring 模式 ==========
    private RaopServer mRaopServer;
    private boolean mIsAirPlayMode = false;

    /** AirPlay 视频的起始位置(ms) —— iPhone 切换设备/重新投屏时通过 /play 的
     *  Start-Position-Seconds 传过来，onPrepared 后跳到这里，避免每次都从头播 */
    private int mAirPlayStartMs = 0;

    // 引擎 fallback 链 —— 记住已经试过哪些，别死循环
    private static final String[] ENGINE_FALLBACK_CHAIN = {
            PlayerEngineFactory.ENGINE_EXOPLAYER,
            PlayerEngineFactory.ENGINE_IJKPLAYER,
            PlayerEngineFactory.ENGINE_NATIVE
    };
    private int mFallbackIndex = 0;   // 当前正在用的引擎在 CHAIN 里的位置
    private boolean mFailing = false; // 防止递归 fallback

    public static void setMediaListener(MediaListener mediaListener) {
        mMediaListener = mediaListener;
    }

    // ============ Activity 生命周期 ============

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.gplayer);

        mAudioManager = (AudioManager) getSystemService(Service.AUDIO_SERVICE);
        mPowerManager = (PowerManager) getSystemService(Service.POWER_SERVICE);
        mKeyguardManager = (KeyguardManager) getSystemService(Service.KEYGUARD_SERVICE);

        surfaceView = (SurfaceView) findViewById(R.id.gplayer_surfaceview);
        surfaceHolder = surfaceView.getHolder();
        surfaceHolder.addCallback(this);
        surfaceHolder.setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);

        initControl();

        Intent intent = getIntent();
        playURI = intent.getStringExtra("playURI");
        mPrefEngine = intent.getStringExtra("engine");

        setTitle(intent);
        currentDisplay = getWindowManager().getDefaultDisplay();

        registerBroadcast();

        // ★ 屏幕常亮 + 强制唤醒 —— 投屏期间绝不允许 TV 自动休眠
        keepScreenOnAndWakeUp();

        // ★ AirPlay Mirroring 模式 —— 由 AirPlayService 第一帧触发拉起
        String action = intent.getAction();
        if (AirPlayService.ACTION_AIRPLAY.equals(action)) {
            mIsAirPlayMode = true;
            Log.i(LOGTAG, "AirPlay Mirroring mode attach");

            // ★ RaopServer 已经在 AirPlayService 里 start 过了（native mDNS + RAOP 监听）
            // Activity 只需要 attach SurfaceView —— VideoPlayer 在 surfaceChanged 时自动 init
            mRaopServer = RaopServer.attachActivitySurface(surfaceView);
            if (mRaopServer == null) {
                Log.e(LOGTAG, "No RaopServer instance! AirPlayService didn't start?");
                finish();
                return;
            }
            // ★ 连接通知 —— 第一帧到达弹 Toast
            mRaopServer.setOnConnectListener(new RaopServer.OnConnectListener() {
                @Override public void onMirroringConnected() {
                    runOnUiThread(() -> {
                        applyMirrorAspect();
                        android.widget.Toast.makeText(GPlayer.this,
                                "AirPlay 屏幕镜像已连接",
                                android.widget.Toast.LENGTH_SHORT).show();
                    });
                }
                @Override public void onMirroringDisconnected() {
                    runOnUiThread(() -> {
                        android.widget.Toast.makeText(GPlayer.this,
                                "AirPlay 屏幕镜像已断开",
                                android.widget.Toast.LENGTH_SHORT).show();
                        exit();
                    });
                }
                // 手机横竖屏切换 → 分辨率变了，重新按新比例摆放 SurfaceView
                @Override public void onVideoSizeChanged(int width, int height) {
                    runOnUiThread(GPlayer.this::applyMirrorAspect);
                }
            });
            Log.i(LOGTAG, "RaopServer attached, port=" + mRaopServer.getPort()
                    + ", serverStarted=" + mRaopServer.isStarted());
            // 首帧可能在本 Activity 起来之前就到了，这里补一次比例调整
            applyMirrorAspect();

        // ★ AirPlay Video 模式 —— iPhone 发 URL，我们 PlayerEngine 拉（和 DLNA 同构）
        } else if (AirPlayService.ACTION_AIRPLAY_VIDEO.equals(action)) {
            mIsAirPlayMode = true;
            Log.i(LOGTAG, "AirPlay Video mode: playURI=" + playURI);
            mAirPlayStartMs = (int) (intent.getFloatExtra("airplay_start_pos", 0f) * 1000);
            if (!TextUtils.isEmpty(playURI)) {
                startPlayback(playURI);
            }
        }
    }

    /**
     * ★ 按镜像视频的真实分辨率调整 SurfaceView 的显示区域（居中、保持宽高比）。
     *   老 AMLogic 平台的硬解会忽略 SCALE_TO_FIT，SurfaceView 铺满 16:9 屏幕时
     *   竖屏镜像（如 500x1080）会被横向拉伸，比例完全不对。
     */
    private void applyMirrorAspect() {
        if (mRaopServer == null) return;
        int vw = mRaopServer.getVideoWidth();
        int vh = mRaopServer.getVideoHeight();
        if (vw <= 0 || vh <= 0) return;
        android.view.ViewGroup parent = (android.view.ViewGroup) surfaceView.getParent();
        if (parent == null) return;
        int pw = parent.getWidth();
        int ph = parent.getHeight();
        if (pw <= 0 || ph <= 0) {
            parent.post(this::applyMirrorAspect);
            return;
        }
        float scale = Math.min((float) pw / vw, (float) ph / vh);
        int w = Math.round(vw * scale);
        int h = Math.round(vh * scale);
        android.widget.FrameLayout.LayoutParams lp =
                (android.widget.FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (lp.width == w && lp.height == h) return;
        lp.width = w;
        lp.height = h;
        lp.gravity = android.view.Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
        Log.i(LOGTAG, "mirror aspect: video=" + vw + "x" + vh + " → view=" + w + "x" + h);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        playURI = intent.getStringExtra("playURI");
        mPrefEngine = intent.getStringExtra("engine");
        mAirPlayStartMs = (int) (intent.getFloatExtra("airplay_start_pos", 0f) * 1000);
        mPausedBySurfaceDestroy = false;  // 新视频 → 清掉 Surface 暂停标志
        if (!TextUtils.isEmpty(playURI)) {
            releaseEngine();
            mFallbackIndex = 0;     // 新视频 → 重置 fallback 链
            mFailing = false;
            startPlayback(playURI);
        }
        setTitle(intent);
        super.onNewIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // ★ 兜底：Activity 从后台回来，如果 Surface 没被销毁（surfaceCreated 不会触发），
        //    就在这里恢复播放。比如分屏/小窗/电视待机没真正销毁 Surface 的场景。
        if (mPausedBySurfaceDestroy && mSurfaceReady && mPlayerEngine != null) {
            mPausedBySurfaceDestroy = false;
            mPlayerEngine.start();
            if (mMediaListener != null) mMediaListener.start();
            Log.i(LOGTAG, "onResume: auto-resume playback");
            mHandler.sendEmptyMessageDelayed(MSG_PROGRESS_UPDATE, 200);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
    }

    @Override
    protected void onStop() {
        // ★ 标记：Activity 进入后台 —— 让 surfaceCreated 回来时知道需要恢复
        mPausedBySurfaceDestroy = true;
        if (mPlayerEngine != null && mPlayerEngine.isPlaying()) {
            mPlayerEngine.pause();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        releaseScreenWakeLock();
        releaseEngine();
        mMediaListener = null;
        unregisterBroadcast();
        super.onDestroy();
    }

    private void releaseEngine() {
        if (mPlayerEngine != null) {
            try {
                mPlayerEngine.stop();
                mPlayerEngine.release();
            } catch (Throwable t) {
                Log.w(LOGTAG, "releaseEngine error", t);
            }
            mPlayerEngine = null;
        }
    }

    // ============ 初始化 UI ============

    private void setTitle(Intent intent) {
        String name = intent.getStringExtra("name");
        if (!TextUtils.isEmpty(name)) {
            mVideoTitle.setText(name);
        }
    }

    private void initControl() {
        mBufferLayout = (RelativeLayout) findViewById(R.id.buffer_info);
        mProgressBarPreparing = (ProgressBar) findViewById(R.id.player_prepairing);
        mTextProgress = (TextView) findViewById(R.id.prepare_progress);
        mTextInfo = (TextView) findViewById(R.id.info);

        mLayoutTop = (RelativeLayout) findViewById(R.id.layout_top);
        mVideoTitle = (TextView) findViewById(R.id.video_title);
        mLeftButton = (Button) findViewById(R.id.topBar_back);
        mRightButton = (Button) findViewById(R.id.topBar_list_switch);
        mLeftButton.setOnClickListener(this);
        mRightButton.setOnClickListener(this);
        // ★ 返回按钮也叠金色焦点 ring
        mLeftButton.setBackground(wrapWithFocusRing(mLeftButton.getBackground()));

        mTextViewTime = (TextView) findViewById(R.id.current_time);
        mTextViewLength = (TextView) findViewById(R.id.totle_time);
        mPauseButton = (ImageButton) findViewById(R.id.play);
        mPauseButton.setOnClickListener(this);
        mLayoutBottom = (LinearLayout) findViewById(R.id.layout_control);
        // ★ 播放/暂停按钮叠金色焦点 ring（updatePausePlay 里也会重新构造）
        mPauseButton.setBackground(wrapWithFocusRing(mPauseButton.getBackground()));

        mSeekBarProgress = (SeekBar) findViewById(R.id.seekBar_progress);
        mSeekBarProgress.setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {}

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int id = seekBar.getId();
                switch (id) {
                    case R.id.seekBar_progress:
                        if (mCanSeek && mPlayerEngine != null) {
                            int position = seekBar.getProgress();
                            mPlayerEngine.seekTo(position);
                            if (mMediaListener != null) {
                                mMediaListener.positionChanged(position);
                            }
                        }
                        break;
                    default:
                        break;
                }
            }
        });

        mSound = (ImageView) findViewById(R.id.sound);
        mSound.setOnClickListener(this);
        mSeekBarSound = (SeekBar) findViewById(R.id.seekBar_sound);
        mSeekBarSound.setMax(mAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        mSeekBarSound.setProgress(mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC));
        mSeekBarSound.setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0);
            }
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
    }

    // ============ 退出 ============

    private void exit() {
        // ★ Activity 退出只 detach Surface + stop player，native server 继续留在 AirPlayService 里
        if (mRaopServer != null) {
            mRaopServer.detachSurface();  // stop VideoPlayer/AudioPlayer, native 继续监听
            mRaopServer = null;
        }
        releaseScreenWakeLock();
        releaseEngine();
        finish();
    }

    // ============ 屏幕常亮 & 强制唤醒 ============

    /**
     * ★ 投屏期间必须阻止 TV 自动进入待机/黑屏。
     * 三层防线：
     *   1) FLAG_KEEP_SCREEN_ON —— Window 级别的屏幕常亮（所有 Android 都有效）
     *   2) SCREEN_BRIGHT_WAKE_LOCK + ACQUIRE_CAUSES_WAKEUP —— 硬件级别常亮，且 TV 已在待机时强制点亮
     *   3) ON_AFTER_RELEASE —— 释放后保持亮一会
     *
     *   再配合 KeyguardManager.requestDismissKeyguard() 尝试解除锁屏。
     */
    private void keepScreenOnAndWakeUp() {
        try {
            // 1. Window FLAG —— Activity 级别常亮（优先级低，电视 ROM 可能忽略）
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            );
            Log.i(LOGTAG, "Window flags set: KEEP_SCREEN_ON | SHOW_WHEN_LOCKED");

            // API 27+ 额外加 TURN_SCREEN_ON（强制点亮）
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
                Log.i(LOGTAG, "Window flag TURN_SCREEN_ON added (API 27+)");
            }

            // 2. WakeLock —— 硬件级别锁（电视 ROM 必须要这个，否则几分钟后还是会黑屏）
            if (mPowerManager != null) {
                int flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                        | PowerManager.ACQUIRE_CAUSES_WAKEUP     // ★ 真在待机时强制点亮
                        | PowerManager.ON_AFTER_RELEASE;         // 释放后保持亮一会
                mScreenWakeLock = mPowerManager.newWakeLock(flags, "DroidDLNA:CastPlay");
                mScreenWakeLock.setReferenceCounted(false);  // 手动管理，不用嵌套 acquire/release
                mScreenWakeLock.acquire();                   // 不传 timeout，我们自己控制
                Log.i(LOGTAG, "WakeLock acquired: SCREEN_BRIGHT | CAUSES_WAKEUP | ON_AFTER_RELEASE");
            }

            // 3. 尝试解除锁屏（如果有）
            if (mKeyguardManager != null
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && mKeyguardManager.isKeyguardLocked()) {
                mKeyguardManager.requestDismissKeyguard(this, null);
                Log.i(LOGTAG, "Keyguard dismiss requested");
            }

        } catch (Throwable t) {
            Log.w(LOGTAG, "keepScreenOnAndWakeUp failed (ignored)", t);
            // 电视 ROM 上某些 API 可能不存在或抛异常，别让它影响播放
        }
    }

    /** 释放屏幕常亮 —— 退出投屏时调用 */
    private void releaseScreenWakeLock() {
        try {
            getWindow().clearFlags(
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            );
            if (mScreenWakeLock != null && mScreenWakeLock.isHeld()) {
                mScreenWakeLock.release();
                Log.i(LOGTAG, "WakeLock released");
            }
            mScreenWakeLock = null;
        } catch (Throwable t) {
            Log.w(LOGTAG, "releaseScreenWakeLock failed", t);
        }
    }

    // ============ 按键 / 点击 ============

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int keyCode = event.getKeyCode();

            // BACK 键 —— 双击退出
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                long now = System.currentTimeMillis();
                if (now - mLastBackTime < 2000 && mBackCount >= 1) {
                    exit();
                    return true;
                }
                mBackCount = 1;
                mLastBackTime = now;
                Toast.makeText(this, R.string.player_exit, Toast.LENGTH_SHORT).show();
                mHandler.removeMessages(MSG_RESET_BACK_COUNT);
                mHandler.sendEmptyMessageDelayed(MSG_RESET_BACK_COUNT, 3000);
                return true;
            }

            // Enter / DPAD_CENTER —— 遥控器点击
            if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                View focus = getCurrentFocus();
                if (focus != null && focus.isClickable()) {
                    focus.performClick();
                    mHandler.removeMessages(MSG_HIDDEN_CONTROL);
                    mHandler.sendEmptyMessageDelayed(MSG_HIDDEN_CONTROL, 10000);
                    return true;
                }
            }

            View focus = getCurrentFocus();
            if (focus != null) {
                // ★ 自定义 SeekBar DPAD 行为 —— 不走 Android 默认的 min/max 跳变
                // 进度 SeekBar: LEFT/RIGHT = ±10 秒
                if (focus == mSeekBarProgress) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                        seekRelative(-10000);
                        scheduleControlVisible();
                        return true;
                    }
                    if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        seekRelative(10000);
                        scheduleControlVisible();
                        return true;
                    }
                }
                // 音量 SeekBar: LEFT/RIGHT = 音量±1，不跳到 min/max
                if (focus == mSeekBarSound) {
                    int curVol = mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int maxVol = mAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                        int newVol = Math.max(0, curVol - 1);
                        mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0);
                        mSeekBarSound.setProgress(newVol);
                        if (newVol == 0) isMute = true;
                        else isMute = false;
                        scheduleControlVisible();
                        return true;
                    }
                    if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        int newVol = Math.min(maxVol, curVol + 1);
                        mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0);
                        mSeekBarSound.setProgress(newVol);
                        isMute = false;
                        scheduleControlVisible();
                        return true;
                    }
                }
            }

            // 物理音量键 —— 也更新 SeekBar UI
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                int cur = mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, cur - 1), 0);
                mSeekBarSound.setProgress(Math.max(0, cur - 1));
                isMute = cur - 1 == 0;
                scheduleControlVisible();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                int cur = mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = mAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(max, cur + 1), 0);
                mSeekBarSound.setProgress(Math.min(max, cur + 1));
                isMute = false;
                scheduleControlVisible();
                return true;
            }

            // 任何按键都亮一下控制条（如果隐藏了）
            if (mLayoutTop.getVisibility() != View.VISIBLE) {
                mLayoutTop.setVisibility(View.VISIBLE);
                mLayoutBottom.setVisibility(View.VISIBLE);
                mHandler.removeMessages(MSG_HIDDEN_CONTROL);
                mHandler.sendEmptyMessageDelayed(MSG_HIDDEN_CONTROL, 10000);
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** 让控制条再亮一会 */
    private void scheduleControlVisible() {
        mLayoutTop.setVisibility(View.VISIBLE);
        mLayoutBottom.setVisibility(View.VISIBLE);
        mHandler.removeMessages(MSG_HIDDEN_CONTROL);
        mHandler.sendEmptyMessageDelayed(MSG_HIDDEN_CONTROL, 10000);
    }

    /** 相对 seek —— 用于遥控器左/右键快进快退 */
    private void seekRelative(int deltaMs) {
        if (mPlayerEngine == null) return;
        int cur = mPlayerEngine.getCurrentPosition();
        int dur = mPlayerEngine.getDuration();
        int target = Math.max(0, Math.min(dur > 0 ? dur : cur + deltaMs, cur + deltaMs));
        if (dur > 0 && mSeekBarProgress.getMax() != dur) {
            mSeekBarProgress.setMax(dur);
            mTextViewLength.setText(Utils.secToTime(dur / 1000));
        }
        mPlayerEngine.seekTo(target);
        if (mMediaListener != null) mMediaListener.positionChanged(target);
        // 刷新进度条显示
        mSeekBarProgress.setProgress(target);
        mTextViewTime.setText(Utils.secToTime(target / 1000));
    }

    @Override
    public void onClick(View v) {
        int id = v.getId();
        switch (id) {
            case R.id.topBar_back:
                exit();
                break;
            case R.id.sound:
                isMute = !isMute;
                if (mPlayerEngine != null) {
                    mPlayerEngine.setMute(isMute);
                } else {
                    mAudioManager.setStreamMute(AudioManager.STREAM_MUSIC, isMute);
                }
                mAudioManager.setStreamMute(AudioManager.STREAM_MUSIC, isMute);
                if (isMute) {
                    mSound.setImageResource(R.drawable.phone_480_sound_mute);
                } else {
                    mSound.setImageResource(R.drawable.phone_480_sound_on);
                }
                break;
            case R.id.play:
                doPauseResume();
                break;
            default:
                break;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getAction();
        if (action == MotionEvent.ACTION_DOWN) {
            int visibility = mLayoutTop.getVisibility();
            if (visibility != View.VISIBLE) {
                mLayoutTop.setVisibility(View.VISIBLE);
                mLayoutBottom.setVisibility(View.VISIBLE);
            } else {
                mLayoutTop.setVisibility(View.GONE);
                mLayoutBottom.setVisibility(View.GONE);
            }
        }
        return false;
    }

    private void updatePausePlay() {
        if (mPlayerEngine == null || mPauseButton == null) return;
        int resource = mPlayerEngine.isPlaying() ? R.drawable.button_pause : R.drawable.button_play;
        Drawable icon = getResources().getDrawable(resource);
        // ★ 每次换图标都重新叠焦点 ring
        mPauseButton.setBackground(wrapWithFocusRing(icon));
    }

    /**
     * ★ 给按钮的原始图标叠一层金色焦点 ring（有状态的 selector）
     * LayerDrawable 两层：[0]=player_focus_ring（响应 View 的 focused/pressed 状态）
     *                     [1]=原始图标（button_pause / player_bt_phone_back 等）
     * View 状态自动传播到 LayerDrawable → 子 Drawable 各自响应自己的状态
     */
    private LayerDrawable wrapWithFocusRing(Drawable original) {
        Drawable ring = getResources().getDrawable(R.drawable.player_focus_ring);
        LayerDrawable ld = new LayerDrawable(new Drawable[]{ring.mutate(), original.mutate()});
        return ld;
    }

    private void doPauseResume() {
        if (mPlayerEngine == null) return;
        if (mPlayerEngine.isPlaying()) {
            mPlayerEngine.pause();
            if (mMediaListener != null) mMediaListener.pause();
        } else {
            mPlayerEngine.start();
            mHandler.sendEmptyMessageDelayed(MSG_PROGRESS_UPDATE, 200);
            if (mMediaListener != null) mMediaListener.start();
        }
        updatePausePlay();
    }

    // ============ Surface 生命周期 ============

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.v(LOGTAG, "surfaceCreated");
        mSurfaceReady = true;
        surfaceHolder = holder;
        // Surface 就绪后，如果已有 URI 还没开始播放，启动播放
        if (!TextUtils.isEmpty(playURI) && mPlayerEngine == null) {
            startPlayback(playURI);
        } else if (mPlayerEngine != null) {
            // 引擎已存在，重新绑定 Surface
            mPlayerEngine.setDisplay(holder);
            // ★ 如果之前是因为 Surface 销毁而暂停的（比如电视待机广告覆盖），自动恢复播放
            if (mPausedBySurfaceDestroy) {
                mPausedBySurfaceDestroy = false;
                mPlayerEngine.start();
                if (mMediaListener != null) mMediaListener.start();
                Log.i(LOGTAG, "Surface recreated, auto-resume playback");
                mHandler.sendEmptyMessageDelayed(MSG_PROGRESS_UPDATE, 200);
            }
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.v(LOGTAG, "surfaceChanged " + width + "x" + height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.v(LOGTAG, "surfaceDestroyed");
        mSurfaceReady = false;
        // ★ Surface 丢失时暂停播放 —— 避免"只有声音没有画面"
        //    典型场景：电视进入待机/屏保/广告界面覆盖了 GPlayer 的 SurfaceView
        if (mPlayerEngine != null && mPlayerEngine.isPlaying()) {
            mPausedBySurfaceDestroy = true;
            mPlayerEngine.pause();
            if (mMediaListener != null) mMediaListener.pause();
            Log.i(LOGTAG, "Surface destroyed, paused playback (will auto-resume on surfaceCreated)");
        }
    }

    // ============ 启动播放（工厂模式核心） ============

    /**
     * 核心入口：通过 PlayerEngineFactory 自动选择引擎并启动播放。
     * 必须在 surfaceCreated 后调用（也可以先调用，引擎会在 setDisplay 后生效）。
     */
    /**
     * 公开入口：开始播放（自动选引擎 + 重置 fallback 链）
     */
    private void startPlayback(String uri) {
        this.playURI = uri;
        this.mFailing = false;

        // 决定初始引擎：
        //   用户指定 mPrefEngine → 用它
        //   否则 → 按 URI 协议选 PlayerEngineFactory.create
        String initialEngine;
        if (!TextUtils.isEmpty(mPrefEngine)) {
            initialEngine = mPrefEngine;
        } else {
            // 用 Factory 选好引擎，再从它的 getType() 反推字符串
            PlayerEngine temp = PlayerEngineFactory.create(this, uri, null);
            initialEngine = temp.getType().name().toLowerCase();
            // EngineType.EXOPLAYER → "exoplayer"，正好和 PlayerEngineFactory 常量一致
        }

        mFallbackIndex = indexOf(initialEngine);
        Log.i(LOGTAG, "startPlayback: initialEngine=" + initialEngine + " uri=" + uri);
        startPlaybackWithEngine(initialEngine);
    }

    /**
     * 内部方法：用指定引擎启动（fallback 链会调这个）
     */
    private void startPlaybackWithEngine(String engineName) {
        if (TextUtils.isEmpty(playURI)) return;

        // 1. 创建引擎
        mPlayerEngine = PlayerEngineFactory.create(this, playURI, engineName);
        mFallbackIndex = indexOf(engineName);
        Log.i(LOGTAG, "Using engine: " + mPlayerEngine.getType() + " (fallbackIndex=" + mFallbackIndex + ")");

        // 2. 绑定回调
        mPlayerEngine.setPlayerCallback(new PlayerEngine.PlayerCallback() {
            @Override
            public void onPrepared() {
                Log.d(LOGTAG, "engine onPrepared — auto start playback");
                readyToPlay = true;

                if (mPlayerEngine != null) {
                    try {
                        mPlayerEngine.start();
                    } catch (Throwable t) {
                        Log.e(LOGTAG, "auto start failed", t);
                    }
                    // ★ AirPlay 续播：iPhone 切换设备/重新投屏时带了 Start-Position，
                    //   起播后跳到该位置，否则每次都从头播
                    if (mAirPlayStartMs > 0) {
                        int target = mAirPlayStartMs;
                        mAirPlayStartMs = 0;
                        try {
                            mPlayerEngine.seekTo(target);
                            Log.i(LOGTAG, "AirPlay resume → seekTo " + target + "ms");
                        } catch (Throwable t) {
                            Log.e(LOGTAG, "AirPlay resume seekTo failed", t);
                        }
                    }
                }

                mHandler.sendEmptyMessage(MSG_PREPARED);
                if (mMediaListener != null) mMediaListener.start();
                updateVideoSize();
                mHandler.sendEmptyMessageDelayed(MSG_PROGRESS_UPDATE, 200);
                mHandler.sendEmptyMessageDelayed(MSG_HIDDEN_CONTROL, 10000);
            }

            @Override
            public void onCompletion() {
                Log.d(LOGTAG, "engine onCompletion");
                mHandler.sendEmptyMessage(MSG_COMPLETION);
                if (mMediaListener != null) mMediaListener.endOfMedia();
                exit();
            }

            @Override
            public void onPlaybackStateChanged(boolean isPlaying) {
                // ★ 引擎异步状态变化 —— 立刻刷新播放/暂停按钮图标
                Log.d(LOGTAG, "engine onPlaybackStateChanged: " + isPlaying);
                mHandler.post(() -> updatePausePlay());
            }

            @Override
            public void onError(String message) {
                Log.e(LOGTAG, "engine onError (engine=" + engineName + ", fallbackIndex=" + mFallbackIndex + "): " + message);

                // ★ 引擎 fallback —— 失败后换下一个引擎重试
                if (!mFailing && mFallbackIndex < ENGINE_FALLBACK_CHAIN.length - 1) {
                    mFailing = true;
                    releaseEngine();
                    mFallbackIndex++;
                    String nextEngine = ENGINE_FALLBACK_CHAIN[mFallbackIndex];
                    Log.i(LOGTAG, ">>> Fallback to engine: " + nextEngine + " (" + engineDisplayName(nextEngine) + ")");
                    Toast.makeText(GPlayer.this,
                            "播放失败，切换到 " + engineDisplayName(nextEngine) + " 重试...",
                            Toast.LENGTH_LONG).show();
                    mHandler.postDelayed(() -> {
                        mFailing = false;
                        startPlaybackWithEngine(nextEngine);
                    }, 500);
                    return;
                }

                // 所有引擎都试过了还失败 → 真正报错
                mFailing = false;
                Message msg = Message.obtain();
                msg.what = MSG_ERROR;
                msg.obj = message;
                mHandler.sendMessage(msg);
            }

            @Override
            public void onInfo(int what, int extra) {
                Log.d(LOGTAG, "engine onInfo what=" + what + " extra=" + extra);
            }

            @Override
            public void onVideoSizeChanged(int width, int height) {
                Log.d(LOGTAG, "engine onVideoSizeChanged " + width + "x" + height);
                videoWidth = width;
                videoHeight = height;
            }
        });

        // 3. 绑定 Surface
        if (mSurfaceReady && surfaceHolder != null) {
            mPlayerEngine.setDisplay(surfaceHolder);
        }

        // 4. 设置数据源 + 异步准备
        mPlayerEngine.setDataSource(playURI);
        mPlayerEngine.prepareAsync();
    }

    /** 引擎名称 → 中文名（给 Toast 显示） */
    private static String engineDisplayName(String name) {
        switch (name) {
            case PlayerEngineFactory.ENGINE_EXOPLAYER: return "ExoPlayer";
            case PlayerEngineFactory.ENGINE_IJKPLAYER: return "IjkPlayer";
            case PlayerEngineFactory.ENGINE_NATIVE: return "系统播放器";
            default: return name;
        }
    }

    /** 引擎名称 → 在 fallback 链中的位置 */
    private static int indexOf(String engineName) {
        for (int i = 0; i < ENGINE_FALLBACK_CHAIN.length; i++) {
            if (ENGINE_FALLBACK_CHAIN[i].equals(engineName)) return i;
        }
        return 0; // 不在链里 → 从第一个开始
    }

    /** 视频尺寸适配（来自原代码） */
    private void updateVideoSize() {
        if (mPlayerEngine == null) return;
        videoWidth = mPlayerEngine.getVideoWidth();
        videoHeight = mPlayerEngine.getVideoHeight();
        if (videoWidth <= 0 || videoHeight <= 0) return;

        int dispW = currentDisplay.getWidth();
        int dispH = currentDisplay.getHeight();

        if (videoWidth > dispW || videoHeight > dispH) {
            float heightRatio = (float) videoHeight / (float) dispH;
            float widthRatio = (float) videoWidth / (float) dispW;
            if (heightRatio > 1 || widthRatio > 1) {
                if (heightRatio > widthRatio) {
                    videoHeight = (int) Math.ceil((double) videoHeight / (float) heightRatio);
                    videoWidth = (int) Math.ceil((double) videoWidth / (float) heightRatio);
                } else {
                    videoHeight = (int) Math.ceil((double) videoHeight / (float) widthRatio);
                    videoWidth = (int) Math.ceil((double) videoWidth / (float) widthRatio);
                }
            }
        }
    }

    // ============ 播放控制 (DLNA BroadcastReceiver 调用) ============

    public void start() {
        if (mPlayerEngine != null) {
            mPlayerEngine.start();
            if (mMediaListener != null) mMediaListener.start();
        }
    }

    public void pause() {
        if (mPlayerEngine != null && mPlayerEngine.isPlaying()) {
            mPlayerEngine.pause();
            if (mMediaListener != null) mMediaListener.pause();
        }
    }

    public void stop() {
        if (mPlayerEngine != null) {
            mPlayerEngine.stop();
            if (mMediaListener != null) mMediaListener.stop();
        }
    }

    public void seekTo(int pos) {
        if (mPlayerEngine != null) {
            mPlayerEngine.seekTo(pos);
            if (mMediaListener != null) mMediaListener.positionChanged(pos);
        }
    }

    public int getCurrentPosition() {
        return mPlayerEngine != null ? mPlayerEngine.getCurrentPosition() : 0;
    }

    public int getDuration() {
        return mPlayerEngine != null ? mPlayerEngine.getDuration() : 0;
    }

    public boolean isPlaying() {
        return mPlayerEngine != null && mPlayerEngine.isPlaying();
    }

    private void syncAirPlayPlaybackState() {
        if (!mIsAirPlayMode || mPlayerEngine == null) return;
        RaopServer raopServer = RaopServer.getInstance();
        if (raopServer == null) return;
        raopServer.updatePlaybackState(mPlayerEngine.getCurrentPosition(),
                mPlayerEngine.getDuration());
    }

    // ============ Handler ============

    private Handler mHandler = new Handler() {
        public void handleMessage(Message msg) {
            switch (msg.what) {
                case MSG_PREPARED:
                    mBufferLayout.setVisibility(View.GONE);
                    readyToPlay = true;
                    updatePausePlay();
                    break;

                case MSG_PROGRESS_UPDATE:
                    // BUFFERING/暂停时也要刷新：起播 seek 会短暂进入 BUFFERING，
                    // 直接 break 会让 SeekBar 停在默认 max=100，并中断 iPhone 进度同步。
                    if (mPlayerEngine == null) break;

                    int position = mPlayerEngine.getCurrentPosition();
                    int duration = mPlayerEngine.getDuration();
                    syncAirPlayPlaybackState();

                    if (mMediaListener != null) {
                        mMediaListener.positionChanged(position);
                        mMediaListener.durationChanged(duration);
                    }

                    mTextViewLength.setText(Utils.secToTime(duration / 1000));
                    mSeekBarProgress.setMax(duration);
                    mTextViewTime.setText(Utils.secToTime(position / 1000));
                    mSeekBarProgress.setProgress(position);
                    mHandler.sendEmptyMessageDelayed(MSG_PROGRESS_UPDATE, 500);
                    break;

                case MSG_COMPLETION:
                    break;

                case MSG_ERROR:
                    Log.e(LOGTAG, "Player error: " + msg.obj);
                    break;

                case MSG_VOLUME_CHANGED:
                    mSeekBarSound.setProgress(mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC));
                    break;

                case MSG_HIDDEN_CONTROL:
                    mLayoutTop.setVisibility(View.GONE);
                    mLayoutBottom.setVisibility(View.GONE);
                    break;

                case MSG_RESET_BACK_COUNT:
                    mBackCount = 0;
                    break;

                default:
                    break;
            }
        }
    };

    // ============ BroadcastReceiver (DLNA 控制) ============

    private PlayBroadcastReceiver playRecevieBrocast = new PlayBroadcastReceiver();

    public void registerBroadcast() {
        IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(Action.DMR);
        intentFilter.addAction(Action.VIDEO_PLAY);
        // ★ AirPlay Video 控制（Rate = 播放/暂停, Scrub = 跳转, Stop = 退出）
        intentFilter.addAction("com.zxt.dlna.dmp.AirPlay.RATE");
        intentFilter.addAction("com.zxt.dlna.dmp.AirPlay.SCRUB");
        intentFilter.addAction("com.zxt.dlna.dmp.AirPlay.STOP");
        registerReceiver(this.playRecevieBrocast, intentFilter);
    }

    public void unregisterBroadcast() {
        try {
            unregisterReceiver(this.playRecevieBrocast);
        } catch (IllegalArgumentException t) {
            Log.w(LOGTAG, "unregisterBroadcast failed", t);
        }
    }

    class PlayBroadcastReceiver extends BroadcastReceiver {
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            String helpAction = intent.getStringExtra("helpAction");

            // ★ AirPlay 控制命令 —— action 直接就是 AirPlay 命令名
            if (action != null && action.startsWith("com.zxt.dlna.dmp.AirPlay.")) {
                handleAirPlayCommand(action, intent);
                return;
            }
            if (TextUtils.isEmpty(helpAction)) return;

            switch (helpAction) {
                case Action.PLAY:
                    start();
                    updatePausePlay();
                    break;
                case Action.PAUSE:
                    pause();
                    updatePausePlay();
                    break;
                case Action.STOP:
                    stop();
                    break;
                case Action.SEEK: {
                    int position = intent.getIntExtra("position", 0);
                    boolean wasPlaying = mPlayerEngine != null && mPlayerEngine.isPlaying();
                    seekTo(position);
                    if (wasPlaying) {
                        start();
                    }
                    break;
                }
                case Action.SET_VOLUME:
                    int volume = (int) (intent.getDoubleExtra("volume", 0)
                            * mAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    mAudioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0);
                    mHandler.sendEmptyMessageDelayed(MSG_VOLUME_CHANGED, 100);
                    break;
                default:
                    break;
            }
        }
    }

    /** AirPlay Video 控制命令 —— 复用 PlayerEngine，无需特殊处理 */
    private void handleAirPlayCommand(String action, Intent intent) {
        switch (action) {
            case "com.zxt.dlna.dmp.AirPlay.RATE": {
                float rate = intent.getFloatExtra("rate", 1f);
                Log.i(LOGTAG, "AirPlay RATE: " + rate);
                if (rate == 0f) {
                    pause();
                } else {
                    start();
                }
                updatePausePlay();
                break;
            }
            case "com.zxt.dlna.dmp.AirPlay.SCRUB": {
                double normPos = intent.getDoubleExtra("position", 0);
                int dur = getDuration();
                int absPos = (int) (normPos * dur);
                Log.i(LOGTAG, "AirPlay SCRUB: norm=" + normPos + " → abs=" + absPos + "/" + dur);
                boolean wasPlaying = mPlayerEngine != null && mPlayerEngine.isPlaying();
                seekTo(absPos);
                if (wasPlaying) start();
                break;
            }
            case "com.zxt.dlna.dmp.AirPlay.STOP": {
                Log.i(LOGTAG, "AirPlay STOP");
                exit();
                break;
            }
        }
    }

    // ============ MediaListener (保留给 ZxtMediaPlayer 回调) ============

    public interface MediaListener {
        void pause();
        void start();
        void stop();
        void endOfMedia();
        void positionChanged(int position);
        void durationChanged(int duration);
    }
}
