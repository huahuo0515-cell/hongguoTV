package com.hongguotv.builtin

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.util.Log
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteOrder
import java.nio.ByteBuffer

/**
 * Renderer that decodes H.264/HEVC with bundled FFmpeg and draws pixels directly
 * to the video Surface using explicit color matrices. Bypasses vendor MediaCodec
 * and hardware color pipelines completely.
 */
@UnstableApi
class BuiltinVideoRenderer(
    private val enabled: () -> Boolean,
    allowedJoiningTimeMs: Long,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener,
    maxDroppedFramesToNotify: Int,
) : DecoderVideoRenderer(allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify) {

    companion object {
        private const val TAG = "BuiltinVideoRenderer"
        // formats that Red Fruit actually serves
        private fun isSupportedVideoMime(mime: String?) = mime == MimeTypes.VIDEO_H264 || mime == MimeTypes.VIDEO_H265
    }

    private var bitmap: Bitmap? = null
    private var argbInts: IntArray? = null

    override fun getName(): String = "BuiltinFfmpegVideoRenderer"

    override fun supportsFormat(format: Format): Int {
        if (!enabled()) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        if (!isSupportedVideoMime(format.sampleMimeType)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        if (format.cryptoType != Format.NO_VALUE && format.cryptoType != 0) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
        }
        // Check dimensions reasonable (<= 4K)
        if (format.width > 4096 || format.height > 4096) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        return RendererCapabilities.create(
            C.FORMAT_HANDLED,
            RendererCapabilities.ADAPTIVE_NOT_SUPPORTED,
            RendererCapabilities.TUNNELING_NOT_SUPPORTED,
            RendererCapabilities.HARDWARE_ACCELERATION_NOT_SUPPORTED,
            RendererCapabilities.DECODER_SUPPORT_PRIMARY,
            RendererCapabilities.AUDIO_OFFLOAD_NOT_SUPPORTED,
        )
    }

    override fun supportsMixedMimeTypeAdaptation(): Int {
        return RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    }

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
        return BuiltinVideoDecoder(format, cryptoConfig)
    }

    override fun setDecoderOutputMode(outputMode: Int) {
        // DecoderVideoRenderer handles YUV / Surface modes; we read outputBuffer fields directly.
    }

    override fun canReuseDecoder(decoderName: String, oldFormat: Format, newFormat: Format): DecoderReuseEvaluation {
        // Recreate when codec or resolution or SPS changes; flush only for safe same-format changes.
        if (oldFormat.sampleMimeType != newFormat.sampleMimeType || !oldFormat.initializationDataEquals(newFormat)) {
            return DecoderReuseEvaluation(
                decoderName, oldFormat, newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED,
            )
        }
        if (oldFormat.width != newFormat.width || oldFormat.height != newFormat.height) {
            return DecoderReuseEvaluation(
                decoderName, oldFormat, newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_VIDEO_RESOLUTION_CHANGED,
            )
        }
        return DecoderReuseEvaluation(
            decoderName, oldFormat, newFormat,
            DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_FLUSH,
            0,
        )
    }

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            val w = outputBuffer.width
            val h = outputBuffer.height
            val buf = outputBuffer.data
            if (w <= 0 || h <= 0 || buf == null) {
                outputBuffer.release()
                return
            }
            ensureBitmap(w, h)
            val bmp = bitmap!!
            val ints = argbInts!!
            // Decoder already converted the frame to BGRA bytes via libswscale.
            // Reading as little-endian ints gives Android Color ints (0xAARRGGBB).
            buf.position(0)
            val intsBuf = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            intsBuf.get(ints, 0, w * h)
            bmp.setPixels(ints, 0, w, 0, 0, w, h)

            if (surface.isValid) {
                val canvas: Canvas? = try {
                    if (Build.VERSION.SDK_INT >= 23) surface.lockHardwareCanvas()
                    else surface.lockCanvas(null)
                } catch (e: Exception) {
                    try { surface.lockCanvas(null) } catch (e2: Exception) { null }
                }
                if (canvas != null) {
                    try {
                        canvas.drawColor(android.graphics.Color.BLACK)
                        val dst = computeDestRect(canvas.width, canvas.height, w, h)
                        canvas.drawBitmap(bmp, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
                    } finally {
                        try { surface.unlockCanvasAndPost(canvas) } catch (_: Exception) {}
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "render frame failed", e)
        } finally {
            outputBuffer.release()
        }
    }

    private fun ensureBitmap(w: Int, h: Int) {
        val current = bitmap
        if (current != null && current.width == w && current.height == h) return
        current?.recycle()
        bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixelCount = w * h
        argbInts = IntArray(pixelCount)
    }

    private fun computeDestRect(surfaceW: Int, surfaceH: Int, videoW: Int, videoH: Int): Rect {
        if (surfaceW <= 0 || surfaceH <= 0) return Rect(0, 0, videoW, videoH)
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val surfaceAspect = surfaceW.toFloat() / surfaceH.toFloat()
        val outW: Int
        val outH: Int
        if (videoAspect > surfaceAspect) {
            outW = surfaceW
            outH = (surfaceW / videoAspect).toInt()
        } else {
            outH = surfaceH
            outW = (surfaceH * videoAspect).toInt()
        }
        val left = (surfaceW - outW) / 2
        val top = (surfaceH - outH) / 2
        return Rect(left, top, left + outW, top + outH)
    }

    override fun onDisabled() {
        super.onDisabled()
        bitmap?.recycle()
        bitmap = null
        argbInts = null
    }
}
