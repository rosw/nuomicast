package com.zxt.dlna.dmp.airplay;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import tv.danmaku.ijk.media.player.misc.IMediaDataSource;

/**
 * AirPlay Mirroring 视频解码 —— H.264 RTP NAL → MediaCodec → Surface
 *
 * ★ 硬解→软解 fallback（Android 4.4 老电视盒子兼容）：
 *   1. SPS/PPS 到达 → 先尝试 MediaCodec.configure() 硬解
 *   2. 硬解失败 → mFallbackToSoftware=true，起 IjkPlayer 软解
 *   3. 所有后续 NAL 包：
 *      - 硬解模式 → queueInputBuffer() 喂 MediaCodec
 *      - 软解模式 → append 到 H264DataSource，IjkPlayer 实时读
 *
 *   H264DataSource 实现 IjkMediaPlayer.IMediaDataSource 接口（0.8.8 版）
 *   - readAt(long position, byte[] buffer, int offset, int size) 阻塞读
 *   - getSize() 返回当前已写入的总字节数
 *   - close() 关闭 + 唤醒等待线程
 */
public class VideoPlayer extends Thread {

    private static final String TAG = "VideoPlayer";

    private final String mMimeType = "video/avc";
    private final MediaCodec.BufferInfo mBufferInfo = new MediaCodec.BufferInfo();
    private MediaCodec mDecoder = null;
    private Surface mSurface = null;
    private volatile boolean mIsEnd = false;
    private final List<NALPacket> mListBuffer =
            Collections.synchronizedList(new ArrayList<NALPacket>());

    // ============ 软解 fallback 状态 ============

    private volatile boolean mFallbackToSoftware = false;
    private H264DataSource mH264DataSource = null;
    private IjkMediaPlayer mIjkPlayer = null;

    public VideoPlayer(Surface surface) {
        mSurface = surface;
        setName("VideoDecoder");
        start();
    }

    // ============ 停止 ============

    public void stopPlay() {
        mIsEnd = true;
        interrupt();
        try { join(1500); } catch (InterruptedException ignore) {}
        releaseDecoder();
        releaseSoftwareDecoder();
        mListBuffer.clear();
        Log.i(TAG, "stopPlay done, fallback=" + mFallbackToSoftware);
    }

    private synchronized void releaseDecoder() {
        if (mDecoder == null) return;
        try { mDecoder.stop(); } catch (Throwable ignore) {}
        try { mDecoder.release(); } catch (Throwable ignore) {}
        mDecoder = null;
    }

    private synchronized void releaseSoftwareDecoder() {
        if (mH264DataSource != null) {
            mH264DataSource.close();
            mH264DataSource = null;
        }
        if (mIjkPlayer != null) {
            try { mIjkPlayer.stop(); } catch (Throwable ignore) {}
            try { mIjkPlayer.release(); } catch (Throwable ignore) {}
            mIjkPlayer = null;
        }
    }

    // ============ 接收 NAL 包 ============

    public void addPacker(NALPacket nalPacket) {
        if (mIsEnd || nalPacket == null) return;

        if (isSpsPps(nalPacket)) {
            if (mFallbackToSoftware) {
                appendToH264(nalPacket.nalData);
            } else {
                tryConfigureHardware(nalPacket);
            }
        } else {
            if (mFallbackToSoftware) {
                appendToH264(nalPacket.nalData);
            } else {
                mListBuffer.add(nalPacket);
            }
        }
    }

    private boolean isSpsPps(NALPacket nalPacket) {
        return (nalPacket.nalData.length > 4) && (nalPacket.nalData[4] & 0x1F) == 7;
    }

    private void tryConfigureHardware(NALPacket spsPpsPacket) {
        try {
            releaseDecoder();
            MediaFormat format = MediaFormat.createVideoFormat(
                    mMimeType, spsPpsPacket.width, spsPpsPacket.height);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(getSps(spsPpsPacket.nalData)));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(getPps(spsPpsPacket.nalData)));
            mDecoder = MediaCodec.createDecoderByType(mMimeType);
            mDecoder.configure(format, mSurface, null, 0);
            mDecoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
            mDecoder.start();
            Log.i(TAG, "硬解成功: " + spsPpsPacket.width + "x" + spsPpsPacket.height);
        } catch (Throwable t) {
            Log.w(TAG, "硬解失败 → 软解 fallback: " + t.getMessage());
            releaseDecoder();
            switchToSoftware(spsPpsPacket);
        }
    }

    /** 硬解失败 → 切软解。把当前 SPS/PPS 也 append 到 H264DataSource */
    private synchronized void switchToSoftware(NALPacket initialPacket) {
        mFallbackToSoftware = true;
        try {
            mH264DataSource = new H264DataSource();
            mH264DataSource.append(initialPacket.nalData);

            mIjkPlayer = new IjkMediaPlayer();
            mIjkPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 0);
            mIjkPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 100000);
            mIjkPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 10240);
            mIjkPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "avformat.seekable", 0);
            mIjkPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1);

            mIjkPlayer.setDataSource(mH264DataSource);
            mIjkPlayer.setSurface(mSurface);
            mIjkPlayer.setOnPreparedListener(mp -> {
                Log.i(TAG, "IjkPlayer prepared → start()");
                mp.start();
            });
            mIjkPlayer.setOnErrorListener((mp, what, extra) -> {
                Log.e(TAG, "IjkPlayer error: what=" + what + " extra=" + extra);
                return true;
            });
            mIjkPlayer.prepareAsync();
            Log.i(TAG, "软解模式: IjkPlayer prepareAsync sent");
        } catch (Throwable t) {
            Log.e(TAG, "软解 fallback 初始化失败", t);
            mFallbackToSoftware = false;
            releaseSoftwareDecoder();
        }
    }

    private void appendToH264(byte[] data) {
        if (mH264DataSource != null) mH264DataSource.append(data);
    }

    // ============ NAL 分割工具 ============

    private int findSpsPpsSplit(byte[] nalData) {
        for (int i = 4; i < nalData.length - 3; i++) {
            if (nalData[i] == 0 && nalData[i + 1] == 0
                    && nalData[i + 2] == 0 && nalData[i + 3] == 1) {
                return i;
            }
        }
        return -1;
    }

    private byte[] getSps(byte[] nalData) {
        int split = findSpsPpsSplit(nalData);
        if (split < 0) split = nalData.length;
        byte[] sps = new byte[split];
        System.arraycopy(nalData, 0, sps, 0, sps.length);
        return sps;
    }

    private byte[] getPps(byte[] nalData) {
        int split = findSpsPpsSplit(nalData);
        if (split < 0) return nalData;
        byte[] pps = new byte[nalData.length - split];
        System.arraycopy(nalData, split, pps, 0, pps.length);
        return pps;
    }

    // ============ 硬解循环（只处理非 SPS/PPS 的帧） ============

    @Override
    public void run() {
        while (!mIsEnd && !isInterrupted()) {
            if (mFallbackToSoftware) {
                try { sleep(50); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                continue;
            }
            if (mListBuffer.isEmpty()) {
                try { sleep(10); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                continue;
            }
            NALPacket pkt;
            synchronized (mListBuffer) {
                if (mListBuffer.isEmpty()) continue;
                pkt = mListBuffer.remove(0);
            }
            if (pkt != null) doDecode(pkt);
        }
    }

    private void doDecode(NALPacket nalPacket) {
        final int TIMEOUT_USEC = 10000;
        if (mDecoder == null) return;
        ByteBuffer[] inputBuffers;
        try { inputBuffers = mDecoder.getInputBuffers(); }
        catch (Throwable t) { return; }

        int inputBufIndex;
        try { inputBufIndex = mDecoder.dequeueInputBuffer(TIMEOUT_USEC); }
        catch (Throwable t) { return; }
        if (inputBufIndex >= 0) {
            ByteBuffer inputBuf = inputBuffers[inputBufIndex];
            inputBuf.clear();
            inputBuf.put(nalPacket.nalData);
            inputBuf.flip();
            try {
                mDecoder.queueInputBuffer(inputBufIndex, 0,
                        nalPacket.nalData.length, nalPacket.pts, 0);
            } catch (Throwable ignore) {}
        }
        try {
            int outputIndex = mDecoder.dequeueOutputBuffer(mBufferInfo, TIMEOUT_USEC);
            if (outputIndex >= 0) mDecoder.releaseOutputBuffer(outputIndex, true);
        } catch (Throwable ignore) {}
    }

    // ====================================================================
    // H264DataSource —— IjkPlayer.IMediaDataSource 实现（0.8.8 版）
    // 实时 append H.264 NAL 裸流，IjkPlayer 按需 readAt()
    // ====================================================================

    public static class H264DataSource implements IMediaDataSource {

        // 每个 NAL chunk + 它的起始 offset
        private final LinkedList<byte[]> mChunks = new LinkedList<>();
        private final LinkedList<Long> mChunkOffsets = new LinkedList<>();

        private long mTotalSize = 0;
        private final ReentrantLock mLock = new ReentrantLock();
        private final Condition mHasData = mLock.newCondition();
        private volatile boolean mClosed = false;

        /** VideoPlayer 有新 NAL 包时调（Annex B 格式的完整包） */
        public synchronized void append(byte[] data) {
            if (data == null || data.length == 0) return;
            mLock.lock();
            try {
                mChunkOffsets.addLast(mTotalSize);
                mChunks.addLast(data.clone());
                mTotalSize += data.length;
                mHasData.signalAll();
            } finally { mLock.unlock(); }
        }

        /** IjkPlayer 调：从绝对 position 起读 size 字节到 buffer[offset...] */
        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (mClosed) return -1;
            mLock.lock();
            try {
                // 1. 清理已消费的 chunks（所有 chunk.end <= position 的可以丢）
                while (!mChunks.isEmpty()
                        && mChunkOffsets.peekFirst() + mChunks.peekFirst().length <= position) {
                    mChunkOffsets.removeFirst();
                    mChunks.removeFirst();
                }

                // 2. 等到 position + size 有数据（最多 500ms）
                while (mTotalSize < position + size && !mClosed) {
                    try {
                        boolean signaled = mHasData.await(500, TimeUnit.MILLISECONDS);
                        if (!signaled) break;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }
                long available = mTotalSize - position;
                if (mClosed && available <= 0) return -1;
                if (available <= 0) return 0;

                // 3. 跨 chunk copy 到 buffer[offset]
                int copied = 0;
                int remaining = (int) Math.min(size, available);
                long cursor = position;
                Iterator<byte[]> chunkIt = mChunks.iterator();
                Iterator<Long> offsetIt = mChunkOffsets.iterator();

                while (copied < remaining && chunkIt.hasNext()) {
                    long chunkOffset = offsetIt.next();
                    byte[] chunk = chunkIt.next();

                    if (cursor >= chunkOffset + chunk.length) continue;
                    if (cursor < chunkOffset) break;

                    int offsetInChunk = (int) (cursor - chunkOffset);
                    int availableInChunk = chunk.length - offsetInChunk;
                    int copyLen = Math.min(remaining - copied, availableInChunk);

                    System.arraycopy(chunk, offsetInChunk, buffer, offset + copied, copyLen);
                    copied += copyLen;
                    cursor += copyLen;
                }
                return copied > 0 ? copied : 0;
            } finally { mLock.unlock(); }
        }

        @Override
        public long getSize() {
            mLock.lock();
            try { return mTotalSize; } finally { mLock.unlock(); }
        }

        @Override
        public void close() {
            mLock.lock();
            try {
                mClosed = true;
                mHasData.signalAll();
            } finally { mLock.unlock(); }
        }
    }
}
