/*
 * ALAC 解码器封装（Apple 开源 ALACDecoder 的 C 接口）
 *
 * 为什么需要它：iOS AirPlay 的 RAOP 音频有两种编码
 *   - spf=352 / ct=2 → ALAC（iPhone 投屏实测就是这个，B站/腾讯/爱奇艺等 App 的 AirPlay 音频）
 *   - spf=480 / ct=8 → AAC-ELD（老设备）
 * 之前所有音频包都硬塞给 fdk-aac 的 AAC-ELD 解码器 → 每帧 0x5 错误 → 电视永远没声音。
 */

#ifndef ALAC_DECODER_H
#define ALAC_DECODER_H

#include "logger.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct alac_decoder_s alac_decoder_t;

/* frame_length: 每包样本数（RAOP 固定 352）；channels: 声道数（一般 2）
   bit_depth: 16；sample_rate: 44100 */
alac_decoder_t *alac_create(logger_t *logger, int frame_length, int channels,
                            int bit_depth, int sample_rate);

/* 解码一包 ALAC 数据到交错 16bit PCM。
   返回：每声道样本数（如 352），失败返回 < 0。output_size 为 output 的字节数 */
int alac_decode_frame(alac_decoder_t *alac_decoder, unsigned char *input, int input_len,
                      void *output, int output_size);

void alac_free(alac_decoder_t *alac_decoder);

#ifdef __cplusplus
}
#endif

#endif /* ALAC_DECODER_H */
