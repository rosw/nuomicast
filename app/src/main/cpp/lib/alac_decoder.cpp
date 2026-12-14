/*
 * ALAC 解码器封装实现 —— 使用 Apple 开源 ALACDecoder（third_party/alac）
 */

#include <stdlib.h>
#include <string.h>

#include "alac_decoder.h"
#include "../third_party/alac/ALACDecoder.h"
#include "../third_party/alac/ALACBitUtilities.h"

struct alac_decoder_s {
    logger_t *logger;
    ALACDecoder *decoder;
    int frame_length;
    int channels;
};

/* ALACSpecificConfig 是大端结构体，这里手工按大端写 24 字节的 magic cookie：
   RAOP 的 ALAC 参数是固定的 pb=40 / mb=10 / kb=14 / maxRun=255 */
static void
alac_build_cookie(unsigned char *cookie, int frame_length, int channels,
                  int bit_depth, int sample_rate, int big_endian)
{
    memset(cookie, 0, 24);
    if (big_endian) {
        cookie[0] = (frame_length >> 24) & 0xff;
        cookie[1] = (frame_length >> 16) & 0xff;
        cookie[2] = (frame_length >> 8) & 0xff;
        cookie[3] = frame_length & 0xff;
    } else {
        cookie[0] = frame_length & 0xff;
        cookie[1] = (frame_length >> 8) & 0xff;
        cookie[2] = (frame_length >> 16) & 0xff;
        cookie[3] = (frame_length >> 24) & 0xff;
    }
    cookie[4] = 0;      /* compatibleVersion */
    cookie[5] = bit_depth;
    cookie[6] = 40;     /* pb */
    cookie[7] = 10;     /* mb */
    cookie[8] = 14;     /* kb */
    cookie[9] = channels;
    if (big_endian) {
        cookie[10] = 0;     /* maxRun = 255 */
        cookie[11] = 255;
    } else {
        cookie[10] = 255;
        cookie[11] = 0;
    }
    /* maxFrameBytes(12..15) / avgBitRate(16..19) 留 0 */
    if (big_endian) {
        cookie[20] = (sample_rate >> 24) & 0xff;
        cookie[21] = (sample_rate >> 16) & 0xff;
        cookie[22] = (sample_rate >> 8) & 0xff;
        cookie[23] = sample_rate & 0xff;
    } else {
        cookie[20] = sample_rate & 0xff;
        cookie[21] = (sample_rate >> 8) & 0xff;
        cookie[22] = (sample_rate >> 16) & 0xff;
        cookie[23] = (sample_rate >> 24) & 0xff;
    }
}

alac_decoder_t *
alac_create(logger_t *logger, int frame_length, int channels, int bit_depth, int sample_rate)
{
    unsigned char cookie[24];
    alac_decoder_t *alac_decoder;

    if (frame_length <= 0 || channels <= 0) {
        return NULL;
    }
    alac_decoder = (alac_decoder_t *) calloc(1, sizeof(alac_decoder_t));
    if (!alac_decoder) {
        return NULL;
    }
    alac_decoder->logger = logger;
    alac_decoder->frame_length = frame_length;
    alac_decoder->channels = channels;
    alac_decoder->decoder = new ALACDecoder();

    alac_build_cookie(cookie, frame_length, channels, bit_depth, sample_rate, 1);
    int32_t ret = alac_decoder->decoder->Init(cookie, sizeof(cookie));
    /* ★ ALACDecoder::Init 内部用编译期宏判断要不要做字节序翻转，ARM 上老版本会被当成
       大端。这里用 mConfig.frameLength 实测校验：不对就换另一套字节序重新 Init。 */
    if (ret == 0 && alac_decoder->decoder->mConfig.frameLength != (uint32_t) frame_length) {
        logger_log(logger, LOGGER_WARNING,
                   "alac cookie endian mismatch (got frameLength=%u), retry little-endian",
                   alac_decoder->decoder->mConfig.frameLength);
        delete alac_decoder->decoder;
        alac_decoder->decoder = new ALACDecoder();
        alac_build_cookie(cookie, frame_length, channels, bit_depth, sample_rate, 0);
        ret = alac_decoder->decoder->Init(cookie, sizeof(cookie));
    }
    if (ret != 0) {
        logger_log(logger, LOGGER_ERR, "alac Init failed: %d", ret);
        delete alac_decoder->decoder;
        free(alac_decoder);
        return NULL;
    }
    logger_log(logger, LOGGER_INFO, "alac decoder created: frame_length=%d channels=%d rate=%d",
               frame_length, channels, sample_rate);
    logger_log(logger, LOGGER_INFO,
               "alac config after Init: frameLength=%u bitDepth=%u ch=%u pb=%u mb=%u kb=%u rate=%u",
               alac_decoder->decoder->mConfig.frameLength,
               alac_decoder->decoder->mConfig.bitDepth,
               alac_decoder->decoder->mConfig.numChannels,
               alac_decoder->decoder->mConfig.pb,
               alac_decoder->decoder->mConfig.mb,
               alac_decoder->decoder->mConfig.kb,
               alac_decoder->decoder->mConfig.sampleRate);
    return alac_decoder;
}

int
alac_decode_frame(alac_decoder_t *alac_decoder, unsigned char *input, int input_len,
                  void *output, int output_size)
{
    BitBuffer bits;
    uint32_t out_samples = 0;

    if (!alac_decoder || !input || !output) {
        return -1;
    }
    if (output_size < alac_decoder->frame_length * alac_decoder->channels * 2) {
        return -1;
    }
    BitBufferInit(&bits, input, (uint32_t) input_len);
    int32_t ret = alac_decoder->decoder->Decode(&bits, (uint8_t *) output,
                                                (uint32_t) alac_decoder->frame_length,
                                                (uint32_t) alac_decoder->channels,
                                                &out_samples);
    if (ret != 0) {
        logger_log(alac_decoder->logger, LOGGER_DEBUG, "alac Decode error : %d", ret);
        return -1;
    }
    return (int) out_samples;
}

void
alac_free(alac_decoder_t *alac_decoder)
{
    if (alac_decoder) {
        delete alac_decoder->decoder;
        free(alac_decoder);
    }
}
