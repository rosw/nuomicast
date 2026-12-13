package com.zxt.dlna.dmp.airplay;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * AirPlay Audio —— PCM → AudioTrack
 *
 * 原作者 dsafa22/MIT，经 DroidDLNA 改造：
 *   + stopPlay() 等线程退出（原代码没 join，直接返回可能导致 AudioTrack 被用后释放）
 *   + doPlay 正确使用 PCMPacket.data 长度（原硬编码 960 字节）
 *   + 异常保护
 */
public class AudioPlayer extends Thread {

    private static final String TAG = "AudioPlayer";

    private AudioTrack mTrack;
    private final int mChannel = AudioFormat.CHANNEL_OUT_STEREO;
    private final int mSampleRate = 44100;
    private volatile boolean mIsStop = false;
    private final int mAudioFormat = AudioFormat.ENCODING_PCM_16BIT;
    private final List<PCMPacket> mListBuffer =
            Collections.synchronizedList(new ArrayList<PCMPacket>());

    public AudioPlayer() {
        setName("AudioPlayback");
        int minBuf = AudioTrack.getMinBufferSize(mSampleRate, mChannel, mAudioFormat);
        mTrack = new AudioTrack(AudioManager.STREAM_MUSIC, mSampleRate, mChannel,
                mAudioFormat, Math.max(minBuf, 4096), AudioTrack.MODE_STREAM);
        mTrack.play();
        start();
        Log.i(TAG, "AudioTrack started: " + mSampleRate + "Hz stereo, minBuf=" + minBuf);
    }

    public void addPacker(PCMPacket pcmPacket) {
        if (mIsStop) return;
        if (pcmPacket == null || pcmPacket.data == null) return;
        mListBuffer.add(pcmPacket);
    }

    // ============ 停止 ============

    /** 安全停止 AudioTrack + 等待线程退出 */
    public void stopPlay() {
        mIsStop = true;
        interrupt();
        try {
            join(1000);
        } catch (InterruptedException e) {
            Log.w(TAG, "stopPlay join interrupted");
        }
        synchronized (mListBuffer) { mListBuffer.clear(); }
        if (mTrack != null) {
            try {
                mTrack.flush();
                mTrack.stop();
            } catch (Throwable t) { /* ignore */ }
            try {
                mTrack.release();
            } catch (Throwable t) { /* ignore */ }
            mTrack = null;
        }
        Log.i(TAG, "stopPlay done");
    }

    // ============ 播放循环 ============

    @Override
    public void run() {
        while (!mIsStop && !isInterrupted()) {
            if (mListBuffer.isEmpty()) {
                try {
                    sleep(2);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            PCMPacket pkt;
            synchronized (mListBuffer) {
                if (mListBuffer.isEmpty()) continue;
                pkt = mListBuffer.remove(0);
            }
            if (pkt != null) doPlay(pkt);
        }
        Log.i(TAG, "audio loop exited");
    }

    private void doPlay(PCMPacket pcmPacket) {
        if (mTrack == null) return;
        try {
            // ★ 正确使用实际长度，不再硬编码 960
            mTrack.write(pcmPacket.data, 0, pcmPacket.data.length);
        } catch (Throwable t) {
            Log.w(TAG, "doPlay failed", t);
        }
    }
}
