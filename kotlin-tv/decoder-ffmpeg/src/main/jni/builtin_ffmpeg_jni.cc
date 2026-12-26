#include <android/log.h>
#include <jni.h>
#include <cstdint>
#include <cstring>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}

#define LOG_TAG "BuiltinFFmpeg"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

struct DecoderCtx {
    AVCodecContext* codec = nullptr;
    AVPacket* pkt = nullptr;
    AVFrame* frame = nullptr;
    SwsContext* sws = nullptr;
    int swsW = 0, swsH = 0, swsCs = 0, swsRange = -1;
    bool draining = false;

    ~DecoderCtx() {
        if (sws) sws_freeContext(sws);
        if (frame) av_frame_free(&frame);
        if (pkt) av_packet_free(&pkt);
        if (codec) avcodec_free_context(&codec);
    }
};

static int mapColorspace(AVColorSpace cs) {
    if (cs == AVCOL_SPC_BT709) return 1;
    if (cs == AVCOL_SPC_BT2020_NCL || cs == AVCOL_SPC_BT2020_CL) return 2;
    if (cs == AVCOL_SPC_SMPTE170M || cs == AVCOL_SPC_BT470BG) return 3;
    return 0;
}

static void convertToAnnexB(const uint8_t* src, int size, std::vector<uint8_t>& out) {
    out.clear();
    if (size <= 0) return;
    if (size >= 3 && src[0] == 0 && src[1] == 0 &&
        (src[2] == 1 || (size >= 4 && src[2] == 0 && src[3] == 1))) {
        out.assign(src, src + size);
        out.resize(out.size() + AV_INPUT_BUFFER_PADDING_SIZE, 0);
        return;
    }
    out.reserve(size + 64);
    int i = 0;
    bool ok = true;
    while (i + 4 <= size) {
        uint32_t len = ((uint32_t)src[i] << 24) | ((uint32_t)src[i+1] << 16) |
                       ((uint32_t)src[i+2] << 8) | src[i+3];
        i += 4;
        if (len == 0) continue;
        if (len > (uint32_t)(size - i)) { ok = false; break; }
        out.push_back(0); out.push_back(0); out.push_back(0); out.push_back(1);
        out.insert(out.end(), src + i, src + i + len);
        i += (int)len;
    }
    if (i < size) {
        bool onlyZero = true;
        for (int k = i; k < size; ++k) {
            if (src[k] != 0) { onlyZero = false; break; }
        }
        if (!onlyZero) ok = false;
    }
    if (!ok) {
        out.assign(src, src + size);
    }
    out.resize(out.size() + AV_INPUT_BUFFER_PADDING_SIZE, 0);
}

static inline int clip255(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_hongguotv_builtin_BuiltinFfmpegBridge_nativeVersion(JNIEnv* env, jclass) {
    return env->NewStringUTF(LIBAVCODEC_IDENT);
}

JNIEXPORT jlong JNICALL
Java_com_hongguotv_builtin_BuiltinFfmpegBridge_nativeCreate(
        JNIEnv* env, jclass, jint codecId, jbyteArray extraData) {
    AVCodecID id = (codecId == 0) ? AV_CODEC_ID_H264 : AV_CODEC_ID_HEVC;
    const AVCodec* codec = avcodec_find_decoder(id);
    if (!codec) {
        LOGE("decoder not found for codecId=%d", codecId);
        return 0L;
    }
    DecoderCtx* ctx = new DecoderCtx();
    ctx->codec = avcodec_alloc_context3(codec);
    ctx->pkt = av_packet_alloc();
    ctx->frame = av_frame_alloc();
    if (!ctx->codec || !ctx->pkt || !ctx->frame) {
        delete ctx;
        return 0L;
    }

    if (extraData) {
        jsize len = env->GetArrayLength(extraData);
        if (len > 0) {
            ctx->codec->extradata = (uint8_t*)av_mallocz(len + AV_INPUT_BUFFER_PADDING_SIZE);
            if (ctx->codec->extradata) {
                env->GetByteArrayRegion(extraData, 0, len, (jbyte*)ctx->codec->extradata);
                ctx->codec->extradata_size = len;
            }
        }
    }

    ctx->codec->thread_count = 4;
    ctx->codec->thread_type = FF_THREAD_FRAME;
    // Default B-frame reordering is preserved (no LOW_DELAY flag).

    int ret = avcodec_open2(ctx->codec, codec, nullptr);
    if (ret < 0) {
        char errbuf[128];
        av_strerror(ret, errbuf, sizeof(errbuf));
        LOGE("avcodec_open2 failed: %s", errbuf);
        delete ctx;
        return 0L;
    }
    LOGI("opened builtin decoder %s, threads=%d", codec->name, ctx->codec->thread_count);
    return (jlong)(intptr_t)ctx;
}

// Returns: 0 = accepted, 1 = try again later (EAGAIN), <0 = error
JNIEXPORT jint JNICALL
Java_com_hongguotv_builtin_BuiltinFfmpegBridge_nativeDecode(
        JNIEnv* env, jclass, jlong handle, jobject inBuf, jint inSize, jlong ptsUs) {
    DecoderCtx* ctx = (DecoderCtx*)(intptr_t)handle;
    if (!ctx || !ctx->codec) return -1;

    if (inBuf == nullptr || inSize < 0) {
        ctx->draining = true;
        int ret = avcodec_send_packet(ctx->codec, nullptr);
        if (ret == AVERROR(EAGAIN)) return 1;
        if (ret == AVERROR_EOF) return 0;
        return ret < 0 ? -2 : 0;
    }
    if (inSize == 0) return 0;

    const uint8_t* src = (const uint8_t*)env->GetDirectBufferAddress(inBuf);
    if (!src) return -1;

    std::vector<uint8_t> annexb;
    convertToAnnexB(src, inSize, annexb);

    AVPacket* p = av_packet_alloc();
    if (!p) return -1;
    if (av_new_packet(p, (int)annexb.size() - AV_INPUT_BUFFER_PADDING_SIZE) < 0) {
        av_packet_free(&p);
        return -1;
    }
    memcpy(p->data, annexb.data(), annexb.size() - AV_INPUT_BUFFER_PADDING_SIZE);
    p->pts = (int64_t)ptsUs;
    p->dts = AV_NOPTS_VALUE;

    int ret = avcodec_send_packet(ctx->codec, p);
    av_packet_free(&p);
    if (ret == AVERROR(EAGAIN)) return 1;
    if (ret < 0) {
        // Invalid packet from damaged stream: drop it rather than killing playback.
        if (ret == AVERROR_INVALIDDATA) return 0;
        char errbuf[128];
        av_strerror(ret, errbuf, sizeof(errbuf));
        LOGE("avcodec_send_packet error: %s", errbuf);
        return -2;
    }
    return 0;
}

// Returns: 0 = no frame available right now, 1 = frame written, 2 = EOS, <0 = fatal error
JNIEXPORT jint JNICALL
Java_com_hongguotv_builtin_BuiltinFfmpegBridge_nativeReceive(
        JNIEnv* env, jclass, jlong handle, jobject outBuf, jintArray metaArr, jlongArray timeArr) {
    DecoderCtx* ctx = (DecoderCtx*)(intptr_t)handle;
    if (!ctx || !ctx->codec) return -1;

    int ret = avcodec_receive_frame(ctx->codec, ctx->frame);
    if (ret == AVERROR(EAGAIN)) return 0;
    if (ret == AVERROR_EOF) {
        jint m[6] = {0, 0, 0, 0, 0, 0};
        env->SetIntArrayRegion(metaArr, 0, 6, m);
        return 2;
    }
    if (ret < 0) {
        char errbuf[128];
        av_strerror(ret, errbuf, sizeof(errbuf));
        LOGE("avcodec_receive_frame error: %s", errbuf);
        return -2;
    }

    AVFrame* f = ctx->frame;
    int fmt = f->format;
    bool is8 = (fmt == AV_PIX_FMT_YUV420P || fmt == AV_PIX_FMT_YUVJ420P);
    bool is10 = (fmt == AV_PIX_FMT_YUV420P10LE);
    if (!is8 && !is10) {
        LOGE("unsupported pixel format %d", fmt);
        av_frame_unref(f);
        return -3;
    }

    int w = f->width;
    int h = f->height;
    int uvW = (w + 1) / 2;
    int uvH = (h + 1) / 2;
    int ySize = w * h;
    int uvSize = uvW * uvH;
    int total = ySize + 2 * uvSize;

    uint8_t* dst = (uint8_t*)env->GetDirectBufferAddress(outBuf);
    jlong cap = env->GetDirectBufferCapacity(outBuf);
    if (!dst || cap < total) {
        LOGE("output buffer too small: cap=%ld need=%d", (long)cap, total);
        av_frame_unref(f);
        return -4;
    }

    if (is8) {
        for (int y = 0; y < h; ++y) memcpy(dst + y * w, f->data[0] + y * f->linesize[0], w);
        uint8_t* uDst = dst + ySize;
        uint8_t* vDst = dst + ySize + uvSize;
        for (int y = 0; y < uvH; ++y) {
            memcpy(uDst + y * uvW, f->data[1] + y * f->linesize[1], uvW);
            memcpy(vDst + y * uvW, f->data[2] + y * f->linesize[2], uvW);
        }
    } else {
        // 10-bit -> 8-bit downshift
        for (int y = 0; y < h; ++y) {
            const uint16_t* s = (const uint16_t*)(f->data[0] + y * f->linesize[0]);
            uint8_t* d = dst + y * w;
            for (int x = 0; x < w; ++x) d[x] = (uint8_t)(s[x] >> 2);
        }
        uint8_t* uDst = dst + ySize;
        uint8_t* vDst = dst + ySize + uvSize;
        for (int y = 0; y < uvH; ++y) {
            const uint16_t* su = (const uint16_t*)(f->data[1] + y * f->linesize[1]);
            const uint16_t* sv = (const uint16_t*)(f->data[2] + y * f->linesize[2]);
            uint8_t* du = uDst + y * uvW;
            uint8_t* dv = vDst + y * uvW;
            for (int x = 0; x < uvW; ++x) { du[x] = (uint8_t)(su[x] >> 2); dv[x] = (uint8_t)(sv[x] >> 2); }
        }
    }

    int64_t pts = f->best_effort_timestamp;
    if (pts == AV_NOPTS_VALUE) pts = f->pts;

    // meta: [0]=w, [1]=h, [2]=colorspace, [3]=fullRange, [4]=keyFrame
    jint m[6] = {w, h, mapColorspace(f->colorspace), (f->color_range == AVCOL_RANGE_JPEG ? 1 : 0), f->key_frame ? 1 : 0, 0};
    env->SetIntArrayRegion(metaArr, 0, 6, m);
    jlong t[1] = {(jlong)pts};
    env->SetLongArrayRegion(timeArr, 0, 1, t);

    av_frame_unref(f);
    return 1;
}

// Convert tightly packed I420 (in i420Buf) to BGRA bytes (in outBgraBuf) using libswscale.
// colorspace: 0 auto (HD->709, SD->601), 1 BT.709, 2 BT.2020, 3 BT.601. fullRange: 0 limited, 1 full.
JNIEXPORT void JNICALL
Java_com_hongguotv_builtin_BuiltinFfmpegBridge_nativeConvertI420ToBgra(
        JNIEnv* env, jclass, jlong handle, jobject i420Buf, jint w, jint h, jint colorspace, jint fullRange, jobject outBgraBuf) {
    DecoderCtx* ctx = (DecoderCtx*)(intptr_t)handle;
    const uint8_t* src = (const uint8_t*)env->GetDirectBufferAddress(i420Buf);
    uint8_t* dst = (uint8_t*)env->GetDirectBufferAddress(outBgraBuf);
    if (!src || !dst || w <= 0 || h <= 0) return;

    int cs = colorspace;
    if (cs == 0) cs = (w >= 1280 || h >= 720) ? 1 : 3;
    int swsCs = SWS_CS_ITU601;
    if (cs == 1) swsCs = SWS_CS_ITU709;
    else if (cs == 2) swsCs = SWS_CS_BT2020;

    if (ctx) {
        if (!ctx->sws || ctx->swsW != w || ctx->swsH != h || ctx->swsCs != swsCs || ctx->swsRange != fullRange) {
            if (ctx->sws) sws_freeContext(ctx->sws);
            ctx->sws = sws_getContext(w, h, AV_PIX_FMT_YUV420P, w, h, AV_PIX_FMT_BGRA,
                                      SWS_BILINEAR, nullptr, nullptr, nullptr);
            ctx->swsW = w; ctx->swsH = h; ctx->swsCs = swsCs; ctx->swsRange = fullRange;
            if (ctx->sws) {
                sws_setColorspaceDetails(ctx->sws,
                    sws_getCoefficients(swsCs), fullRange ? 1 : 0,
                    sws_getCoefficients(SWS_CS_ITU709), 1,
                    0, 1 << 16, 1 << 16);
            }
        }
        if (!ctx->sws) return;
        int uvW = (w + 1) / 2;
        int uvH = (h + 1) / 2;
        const uint8_t* srcData[4] = { src, src + w * h, src + w * h + uvW * uvH, nullptr };
        int srcStride[4] = { w, uvW, uvW, 0 };
        uint8_t* dstData[4] = { dst, nullptr, nullptr, nullptr };
        int dstStride[4] = { w * 4, 0, 0, 0 };
        sws_scale(ctx->sws, srcData, srcStride, 0, h, dstData, dstStride);
    }
}

JNIEXPORT void JNICALL
Java_com_hongguotv_builtin_BuiltinFfmpegBridge_nativeFlush(JNIEnv* env, jclass, jlong handle) {
    DecoderCtx* ctx = (DecoderCtx*)(intptr_t)handle;
    if (!ctx || !ctx->codec) return;
    avcodec_flush_buffers(ctx->codec);
    av_packet_unref(ctx->pkt);
    av_frame_unref(ctx->frame);
    ctx->draining = false;
}

JNIEXPORT void JNICALL
Java_com_hongguotv_builtin_BuiltinFfmpegBridge_nativeRelease(JNIEnv* env, jclass, jlong handle) {
    DecoderCtx* ctx = (DecoderCtx*)(intptr_t)handle;
    delete ctx;
}

} // extern "C"
