package com.hongguotv.builtin;

import android.util.Log;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.MimeTypes;
import androidx.media3.decoder.CryptoConfig;
import androidx.media3.decoder.Decoder;
import androidx.media3.decoder.DecoderException;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Pure-software H.264 / HEVC decoder backed by bundled FFmpeg.
 * Uses standard blocking queues: input buffers are returned to the pool immediately
 * after copying, and decoded YUV frames are handed to ExoPlayer in display order.
 */
@UnstableApi
public final class BuiltinVideoDecoder implements Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
    private static final String TAG = "BuiltinVideoDecoder";
    private static final int INPUT_BUFFER_COUNT = 8;
    private static final int OUTPUT_BUFFER_COUNT = 4;
    private static final int INITIAL_INPUT_CAPACITY = 2 * 1024 * 1024;
    private static final int MAX_YUV_CAPACITY = 4096 * 2160 * 3 / 2;

    private static final class Job {
        final byte[] data;
        final long ptsUs;
        final boolean eos;
        Job(byte[] data, long ptsUs, boolean eos) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.eos = eos;
        }
    }

    private final String decoderName;
    private final Format inputFormat;
    private final ArrayBlockingQueue<DecoderInputBuffer> inputPool;
    private final LinkedBlockingQueue<Job> jobQueue = new LinkedBlockingQueue<>(64);
    private final ArrayBlockingQueue<VideoDecoderOutputBuffer> outputPool = new ArrayBlockingQueue<>(OUTPUT_BUFFER_COUNT);
    private final LinkedBlockingQueue<VideoDecoderOutputBuffer> readyQueue = new LinkedBlockingQueue<>();

    private final Thread thread;
    private final ByteBuffer yuvScratch = ByteBuffer.allocateDirect(MAX_YUV_CAPACITY);
    private final int[] meta = new int[6];
    private final long[] outTime = new long[1];

    private long handle;
    private volatile boolean released;
    private volatile int flushGeneration;
    private volatile DecoderException error;

    public BuiltinVideoDecoder(Format format, CryptoConfig cryptoConfig) throws DecoderException {
        String mime = format.sampleMimeType;
        int codecId;
        if (MimeTypes.VIDEO_H264.equals(mime)) {
            codecId = 0;
        } else if (MimeTypes.VIDEO_H265.equals(mime)) {
            codecId = 1;
        } else {
            throw new DecoderException("Unsupported mime for builtin decoder: " + mime);
        }
        byte[] extra = buildExtraData(format);
        handle = BuiltinFfmpegBridge.nativeCreate(codecId, extra);
        if (handle == 0) {
            throw new DecoderException("Builtin FFmpeg decoder init failed for " + mime);
        }
        decoderName = "builtin-ffmpeg-" + (codecId == 0 ? "h264" : "hevc");
        inputFormat = format;

        inputPool = new ArrayBlockingQueue<>(INPUT_BUFFER_COUNT);
        for (int i = 0; i < INPUT_BUFFER_COUNT; i++) {
            inputPool.offer(new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL, 64));
        }
        for (int i = 0; i < OUTPUT_BUFFER_COUNT; i++) {
            VideoDecoderOutputBuffer b = new VideoDecoderOutputBuffer(this::recycleOutputBuffer);
            b.mode = C.VIDEO_OUTPUT_MODE_SURFACE_YUV;
            outputPool.offer(b);
        }

        thread = new Thread(this::runDecodeLoop, "BuiltinVideoDecoder");
        thread.start();
        Log.i(TAG, "created " + decoderName + " for " + format.width + "x" + format.height);
    }

    private static byte[] buildExtraData(Format format) {
        List<byte[]> init = format.initializationData;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (init != null) {
            for (byte[] part : init) {
                if (part == null || part.length == 0) continue;
                boolean hasStart = part.length >= 3 && part[0] == 0 && part[1] == 0 &&
                        (part[2] == 1 || (part.length >= 4 && part[2] == 0 && part[3] == 1));
                if (!hasStart) {
                    out.write(0); out.write(0); out.write(0); out.write(1);
                }
                out.write(part, 0, part.length);
            }
        }
        return out.size() > 0 ? out.toByteArray() : null;
    }

    @Override public String getName() { return decoderName; }

    @Override
    public void setOutputStartTimeUs(long outputStartTimeUs) {
        // DecoderVideoRenderer already skips pre-start output frames itself.
    }

    @Override
    public DecoderInputBuffer dequeueInputBuffer() throws DecoderException {
        maybeThrowError();
        return inputPool.poll();
    }

    @Override
    public void queueInputBuffer(DecoderInputBuffer inputBuffer) throws DecoderException {
        maybeThrowError();
        ByteBuffer data = inputBuffer.data;
        byte[] copy = null;
        if (!inputBuffer.isEndOfStream() && data != null) {
            int size = data.limit() - data.position();
            if (size > 0) {
                copy = new byte[size];
                data.get(copy, 0, size);
                data.position(data.limit());
            }
        }
        Job job = new Job(copy, inputBuffer.timeUs, inputBuffer.isEndOfStream());
        inputBuffer.clear();
        inputPool.offer(inputBuffer);
        try {
            jobQueue.offer(job, 2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public VideoDecoderOutputBuffer dequeueOutputBuffer() throws DecoderException {
        maybeThrowError();
        return readyQueue.poll();
    }

    private void recycleOutputBuffer(VideoDecoderOutputBuffer buffer) {
        buffer.clear();
        if (!released) {
            outputPool.offer(buffer);
        }
    }

    @Override
    public void flush() {
        synchronized (jobQueue) {
            flushGeneration++;
            jobQueue.clear();
            // Return not-yet-consumed output buffers to pool
            VideoDecoderOutputBuffer b;
            while ((b = readyQueue.poll()) != null) {
                b.clear();
                if (!released) outputPool.offer(b);
            }
        }
    }

    @Override
    public void release() {
        if (released) return;
        released = true;
        synchronized (jobQueue) {
            jobQueue.clear();
            jobQueue.notifyAll();
        }
        try {
            thread.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void maybeThrowError() throws DecoderException {
        DecoderException e = error;
        if (e != null) throw e;
    }

    private final ByteBuffer reusableInput = ByteBuffer.allocateDirect(6 * 1024 * 1024);

    private void runDecodeLoop() {
        int lastSeenFlush = 0;
        boolean eosDeliveredToPlayer = false;
        Job pendingJob = null;

        try {
            while (!released) {
                int gen;
                synchronized (jobQueue) { gen = flushGeneration; }
                if (gen != lastSeenFlush) {
                    lastSeenFlush = gen;
                    pendingJob = null;
                    eosDeliveredToPlayer = false;
                    jobQueue.clear();
                    BuiltinFfmpegBridge.nativeFlush(handle);
                    VideoDecoderOutputBuffer leftover;
                    while ((leftover = readyQueue.poll()) != null) {
                        recycleOutputBuffer(leftover);
                    }
                    continue;
                }

                if (eosDeliveredToPlayer) {
                    // All frames emitted for this stream. Sleep briefly until flush or new job (e.g. seek).
                    if (pendingJob != null || !jobQueue.isEmpty() || isFlushPending(lastSeenFlush)) {
                        continue;
                    }
                    try { Thread.sleep(20); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                    continue;
                }

                // 1. Reserve a free output buffer BEFORE receiving from FFmpeg (no frame drops).
                VideoDecoderOutputBuffer out = outputPool.poll();
                boolean gotFrameThisRound = false;
                if (out != null) {
                    yuvScratch.clear();
                    int r = BuiltinFfmpegBridge.nativeReceive(handle, yuvScratch, meta, outTime);
                    if (r == BuiltinFfmpegBridge.OUTPUT_FRAME) {
                        gotFrameThisRound = true;
                        long pts = outTime[0];
                        int w = meta[0], h = meta[1], cs = meta[2], full = meta[3];
                        int uvW = (w + 1) / 2, uvH = (h + 1) / 2;
                        int i420Size = w * h + 2 * uvW * uvH;
                        out.clear();
                        out.timeUs = pts;
                        out.mode = C.VIDEO_OUTPUT_MODE_SURFACE_YUV;
                        out.width = w;
                        out.height = h;
                        out.colorspace = cs;
                        int bgraSize = w * h * 4;
                        if (out.data == null || out.data.capacity() < bgraSize) {
                            out.data = ByteBuffer.allocateDirect(bgraSize);
                        }
                        out.data.clear();
                        out.data.limit(bgraSize);
                        yuvScratch.position(0);
                        yuvScratch.limit(i420Size);
                        BuiltinFfmpegBridge.nativeConvertI420ToBgra(handle, yuvScratch, w, h, cs, full, out.data);
                        out.data.position(0);
                        out.format = inputFormat;
                        synchronized (jobQueue) {
                            if (flushGeneration == lastSeenFlush) readyQueue.offer(out);
                            else recycleOutputBuffer(out);
                        }
                        continue;
                    } else if (r == BuiltinFfmpegBridge.OUTPUT_EOS) {
                        recycleOutputBuffer(out);
                        if (!isFlushPending(lastSeenFlush)) {
                            VideoDecoderOutputBuffer eosBuf = outputPool.poll(200, TimeUnit.MILLISECONDS);
                            if (eosBuf != null && !isFlushPending(lastSeenFlush)) {
                                eosBuf.clear();
                                eosBuf.timeUs = C.TIME_END_OF_SOURCE;
                                eosBuf.addFlag(C.BUFFER_FLAG_END_OF_STREAM);
                                eosBuf.mode = C.VIDEO_OUTPUT_MODE_SURFACE_YUV;
                                readyQueue.offer(eosBuf);
                                eosDeliveredToPlayer = true;
                            } else if (eosBuf != null) {
                                recycleOutputBuffer(eosBuf);
                            }
                        }
                        continue;
                    } else if (r < 0) {
                        recycleOutputBuffer(out);
                        throw new DecoderException("FFmpeg nativeReceive failed: " + r);
                    } else {
                        // Nothing ready right now; recycle immediately and feed input.
                        recycleOutputBuffer(out);
                    }
                }

                if (released || isFlushPending(lastSeenFlush)) continue;

                // 2. Feed input jobs
                if (pendingJob == null) {
                    try {
                        pendingJob = jobQueue.poll(gotFrameThisRound ? 1 : 10, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (pendingJob == null) continue;

                if (pendingJob.eos) {
                    int ret = BuiltinFfmpegBridge.nativeDecode(handle, null, -1, 0);
                    if (ret == 0) {
                        pendingJob = null;
                    } else if (ret == 1) {
                        // Input full, loop around to receive more frames
                        if (!gotFrameThisRound) {
                            try { Thread.sleep(3); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                        }
                    } else {
                        throw new DecoderException("FFmpeg send EOS failed: " + ret);
                    }
                } else {
                    byte[] data = pendingJob.data;
                    if (data != null && data.length > 0) {
                        if (data.length > reusableInput.capacity()) {
                            Log.w(TAG, "input packet larger than buffer, skipping: " + data.length);
                            pendingJob = null;
                            continue;
                        }
                        reusableInput.clear();
                        reusableInput.put(data);
                        reusableInput.position(0);
                        reusableInput.limit(data.length);
                        int ret = BuiltinFfmpegBridge.nativeDecode(handle, reusableInput, data.length, pendingJob.ptsUs);
                        if (ret == 0) {
                            pendingJob = null;
                        } else if (ret == 1) {
                            if (!gotFrameThisRound) {
                                try { Thread.sleep(3); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                            }
                        } else {
                            throw new DecoderException("FFmpeg send packet failed: " + ret);
                        }
                    } else {
                        pendingJob = null;
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "decode loop crashed", t);
            synchronized (lockForError) {
                if (!released) error = (t instanceof DecoderException) ? (DecoderException) t : new DecoderException("Builtin decoder failed", t);
            }
        } finally {
            synchronized (lockForError) {
                if (handle != 0) {
                    BuiltinFfmpegBridge.nativeRelease(handle);
                    handle = 0;
                }
            }
        }
    }

    private final Object lockForError = new Object();

    private boolean isFlushPending(long lastSeenFlush) {
        synchronized (jobQueue) {
            return flushGeneration != lastSeenFlush;
        }
    }
}
