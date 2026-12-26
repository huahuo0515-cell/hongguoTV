package com.hongguotv.builtin;

import java.nio.ByteBuffer;

/**
 * JNI bridge to the bundled FFmpeg H.264 / HEVC software decoders.
 * Decoded frames are returned as tightly packed I420 and converted to ARGB in native code
 * with explicit BT.601 / BT.709 / BT.2020 matrices so vendor hardware never alters colors.
 */
public final class BuiltinFfmpegBridge {
    static {
        System.loadLibrary("builtinffmpeg");
    }

    public static final int OUTPUT_NONE = 0;
    public static final int OUTPUT_FRAME = 1;
    public static final int OUTPUT_EOS = 2;

    private BuiltinFfmpegBridge() {}

    public static native String nativeVersion();

    /** codecId: 0 = H.264, 1 = HEVC. extraData: Annex-B SPS/PPS(/VPS) or null. */
    public static native long nativeCreate(int codecId, byte[] extraData);

    /** ptsUs in microseconds. Pass inBuf=null, inSize=-1 to signal end-of-stream. Returns 0 ok, 1 busy, <0 error. */
    public static native int nativeDecode(long handle, ByteBuffer inBuf, int inSize, long ptsUs);

    /** Returns 0 none, 1 frame, 2 EOS, <0 error. meta = [w, h, colorspace(0/1/2), fullRange(0/1), key]. */
    public static native int nativeReceive(long handle, ByteBuffer outYuv, int[] meta, long[] outTime);

    /** Converts tightly packed I420 in i420Buf to BGRA bytes in outBgraBuf using libswscale. */
    public static native void nativeConvertI420ToBgra(long handle, ByteBuffer i420Buf, int w, int h, int colorspace, int fullRange, ByteBuffer outBgraBuf);

    public static native void nativeFlush(long handle);

    public static native void nativeRelease(long handle);
}
