package com.dsh.bilicrawler;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.nio.ByteBuffer;

/**
 * Losslessly muxes Bilibili DASH video (.m4s) and audio (.m4s) tracks into MP4/M4A
 * using Android's built-in MediaExtractor + MediaMuxer (no external ffmpeg required).
 */
public final class MuxerUtil {
    private MuxerUtil() {}

    public static void mergeAv(String videoPath, String audioPath, String outPath) throws Exception {
        MediaExtractor vExt = new MediaExtractor();
        MediaExtractor aExt = audioPath != null ? new MediaExtractor() : null;
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            vExt.setDataSource(videoPath);
            int vSrcIdx = findTrack(vExt, "video/");
            if (vSrcIdx < 0) {
                throw new IllegalStateException("未在视频流中找到视频轨道");
            }
            vExt.selectTrack(vSrcIdx);
            MediaFormat vFmt = vExt.getTrackFormat(vSrcIdx);

            int aSrcIdx = -1;
            MediaFormat aFmt = null;
            if (aExt != null) {
                aExt.setDataSource(audioPath);
                aSrcIdx = findTrack(aExt, "audio/");
                if (aSrcIdx >= 0) {
                    aExt.selectTrack(aSrcIdx);
                    aFmt = aExt.getTrackFormat(aSrcIdx);
                }
            }

            muxer = new MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int vDstIdx = muxer.addTrack(vFmt);
            int aDstIdx = (aFmt != null) ? muxer.addTrack(aFmt) : -1;

            muxer.start();
            started = true;

            copySamples(vExt, muxer, vDstIdx, vFmt);
            if (aExt != null && aDstIdx >= 0) {
                copySamples(aExt, muxer, aDstIdx, aFmt);
            }
        } finally {
            safeClose(vExt);
            safeClose(aExt);
            if (muxer != null) {
                if (started) {
                    try { muxer.stop(); } catch (Exception ignored) {}
                }
                try { muxer.release(); } catch (Exception ignored) {}
            }
        }
    }

    public static void remuxAudio(String audioPath, String outPath) throws Exception {
        MediaExtractor aExt = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            aExt.setDataSource(audioPath);
            int aSrcIdx = findTrack(aExt, "audio/");
            if (aSrcIdx < 0) {
                throw new IllegalStateException("未在音频流中找到音轨");
            }
            aExt.selectTrack(aSrcIdx);
            MediaFormat aFmt = aExt.getTrackFormat(aSrcIdx);

            muxer = new MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int aDstIdx = muxer.addTrack(aFmt);
            muxer.start();
            started = true;

            copySamples(aExt, muxer, aDstIdx, aFmt);
        } finally {
            safeClose(aExt);
            if (muxer != null) {
                if (started) {
                    try { muxer.stop(); } catch (Exception ignored) {}
                }
                try { muxer.release(); } catch (Exception ignored) {}
            }
        }
    }

    private static int findTrack(MediaExtractor ext, String mimePrefix) {
        int count = ext.getTrackCount();
        for (int i = 0; i < count; i++) {
            MediaFormat fmt = ext.getTrackFormat(i);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(mimePrefix)) {
                return i;
            }
        }
        return -1;
    }

    private static void copySamples(MediaExtractor ext, MediaMuxer muxer, int dstTrack, MediaFormat fmt) {
        int cap = 1024 * 1024;
        if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            cap = Math.max(cap, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
        }
        ByteBuffer buf = ByteBuffer.allocateDirect(cap);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long lastPts = -1L;

        while (true) {
            buf.clear();
            int size;
            try {
                size = ext.readSampleData(buf, 0);
            } catch (IllegalArgumentException tooSmall) {
                if (cap < 8 * 1024 * 1024) {
                    cap *= 2;
                    buf = ByteBuffer.allocateDirect(cap);
                    continue;
                }
                throw tooSmall;
            }
            if (size < 0) {
                break;
            }
            long pts = ext.getSampleTime();
            if (pts < 0) pts = 0;
            if (pts < lastPts) pts = lastPts;
            lastPts = pts;

            info.offset = 0;
            info.size = size;
            info.presentationTimeUs = pts;
            info.flags = mapFlags(ext.getSampleFlags());

            muxer.writeSampleData(dstTrack, buf, info);
            ext.advance();
        }
    }

    private static int mapFlags(int extractorFlags) {
        int flags = 0;
        if ((extractorFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            flags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
        }
        if ((extractorFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            flags |= MediaCodec.BUFFER_FLAG_PARTIAL_FRAME;
        }
        return flags;
    }

    private static void safeClose(MediaExtractor ext) {
        if (ext != null) {
            try { ext.release(); } catch (Exception ignored) {}
        }
    }
}
