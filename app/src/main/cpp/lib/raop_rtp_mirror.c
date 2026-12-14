/*
 * Copyright (c) 2019 dsafa22, All Rights Reserved.
 *
 * This library is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 2.1 of the License, or (at your option) any later version.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 */

#include "raop_rtp_mirror.h"

#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <assert.h>
#include <errno.h>

#include "raop.h"
#include "netutils.h"
#include "compat.h"
#include "logger.h"
#include "byteutils.h"
#include "mirror_buffer.h"
#include "stream.h"


struct h264codec_s {
    unsigned char compatibility;
    short lengthofPPS;
    short lengthofSPS;
    unsigned char level;
    unsigned char numberOfPPS;
    unsigned char* picture_parameter_set;
    unsigned char profile_high;
    unsigned char reserved3andSPS;
    unsigned char reserved6andNAL;
    unsigned char* sequence;
    unsigned char version;
};

struct raop_rtp_mirror_s {
    logger_t *logger;
    raop_callbacks_t callbacks;

    /* Buffer to handle all resends */
    mirror_buffer_t *buffer;

    raop_rtp_mirror_t *mirror;
    /* Remote address as sockaddr */
    struct sockaddr_storage remote_saddr;
    socklen_t remote_saddr_len;

    /* MUTEX LOCKED VARIABLES START */
    /* These variables only edited mutex locked */
    int running;
    int joined;

    int flush;
    thread_handle_t thread_mirror;
    thread_handle_t thread_time;
    mutex_handle_t run_mutex;

    mutex_handle_t time_mutex;
    cond_handle_t time_cond;
    /* MUTEX LOCKED VARIABLES END */
    int mirror_data_sock, mirror_time_sock;

    unsigned short mirror_data_lport;
    // client ntp port
    unsigned short mirror_timing_rport;
    unsigned short mirror_timing_lport;

    /* 这条镜像流到底有没有加密：-1 未判定，1 加密，2 明文 */
    int stream_encrypted;
};

static int
raop_rtp_parse_remote(raop_rtp_mirror_t *raop_rtp_mirror, const unsigned char *remote, int remotelen)
{
    char current[25];
    int family;
    int ret;
    assert(raop_rtp_mirror);
    if (remotelen == 4) {
        family = AF_INET;
    } else if (remotelen == 16) {
        family = AF_INET6;
    } else {
        return -1;
    }
    memset(current, 0, sizeof(current));
    sprintf(current, "%d.%d.%d.%d", remote[0], remote[1], remote[2], remote[3]);
    logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "raop_rtp_parse_remote ip = %s", current);
    ret = netutils_parse_address(family, current,
                                 &raop_rtp_mirror->remote_saddr,
                                 sizeof(raop_rtp_mirror->remote_saddr));
    if (ret < 0) {
        return -1;
    }
    raop_rtp_mirror->remote_saddr_len = ret;
    return 0;
}

#define NO_FLUSH (-42)
raop_rtp_mirror_t *raop_rtp_mirror_init(logger_t *logger, raop_callbacks_t *callbacks, const unsigned char *remote, int remotelen,
                                        const unsigned char *aeskey, const unsigned char *ecdh_secret, unsigned short timing_rport)
{
    raop_rtp_mirror_t *raop_rtp_mirror;

    assert(logger);
    assert(callbacks);

    raop_rtp_mirror = calloc(1, sizeof(raop_rtp_mirror_t));
    if (!raop_rtp_mirror) {
        return NULL;
    }
    raop_rtp_mirror->logger = logger;
    raop_rtp_mirror->mirror_timing_rport = timing_rport;

    memcpy(&raop_rtp_mirror->callbacks, callbacks, sizeof(raop_callbacks_t));
    raop_rtp_mirror->buffer = mirror_buffer_init(logger, aeskey, ecdh_secret);
    if (!raop_rtp_mirror->buffer) {
        free(raop_rtp_mirror);
        return NULL;
    }
    if (raop_rtp_parse_remote(raop_rtp_mirror, remote, remotelen) < 0) {
        free(raop_rtp_mirror);
        return NULL;
    }
    raop_rtp_mirror->running = 0;
    raop_rtp_mirror->joined = 1;
    raop_rtp_mirror->flush = NO_FLUSH;
    raop_rtp_mirror->stream_encrypted = -1;

    MUTEX_CREATE(raop_rtp_mirror->run_mutex);
    MUTEX_CREATE(raop_rtp_mirror->time_mutex);
    COND_CREATE(raop_rtp_mirror->time_cond);
    return raop_rtp_mirror;
}

void
raop_rtp_init_mirror_aes(raop_rtp_mirror_t *raop_rtp_mirror, uint64_t streamConnectionID)
{
    mirror_buffer_init_aes(raop_rtp_mirror->buffer, streamConnectionID);
}

/**
 * ntp
 */
static THREAD_RETVAL
raop_rtp_mirror_thread_time(void *arg)
{
    raop_rtp_mirror_t *raop_rtp_mirror = arg;
    assert(raop_rtp_mirror);
    struct sockaddr_storage saddr;
    socklen_t saddrlen;
    unsigned char packet[128];
    unsigned int packetlen;
    int first = 0;
    unsigned char time[48]={35,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
    uint64_t base = now_us();
    uint64_t rec_pts = 0;
    while (1) {
        MUTEX_LOCK(raop_rtp_mirror->run_mutex);
        if (!raop_rtp_mirror->running) {
            MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
            break;
        }
        MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
        uint64_t send_time = now_us() - base + rec_pts;

        byteutils_put_timeStamp(time, 40, send_time);
        logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "raop_rtp_mirror_thread_time send time 48 bytes, port = %d", raop_rtp_mirror->mirror_timing_rport);
        struct sockaddr_in *addr = (struct sockaddr_in *)&raop_rtp_mirror->remote_saddr;
        addr->sin_port = htons(raop_rtp_mirror->mirror_timing_rport);
        int sendlen = sendto(raop_rtp_mirror->mirror_time_sock, (char *)time, sizeof(time), 0, (struct sockaddr *) &raop_rtp_mirror->remote_saddr, raop_rtp_mirror->remote_saddr_len);
        logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "raop_rtp_mirror_thread_time sendlen = %d", sendlen);

        saddrlen = sizeof(saddr);
        packetlen = recvfrom(raop_rtp_mirror->mirror_time_sock, (char *)packet, sizeof(packet), 0,
                             (struct sockaddr *)&saddr, &saddrlen);
        logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "raop_rtp_mirror_thread_time receive time packetlen = %d", packetlen);
        /* ★ 超时/失败（手机停止回时间包）时直接回到循环顶部重新检查 running，
           不能拿未填充的 packet 解析时间戳，更不能在这里阻塞住导致 stop 时 join 永久卡死 */
        if (packetlen <= 0) {
            continue;
        }
        /* 16-24 系统时钟最后一次被设定或更新的时间。 */
        uint64_t Reference_Timestamp = byteutils_read_timeStamp(packet, 16);
        /* 24-32 NTP请求报文离开发送端时发送端的本地时间。  T1 */
        uint64_t Origin_Timestamp = byteutils_read_timeStamp(packet, 24);
        /* 32-40 NTP请求报文到达接收端时接收端的本地时间。 T2 */
        uint64_t Receive_Timestamp = byteutils_read_timeStamp(packet, 32);
        /* 40-48 Transmit Timestamp：应答报文离开应答者时应答者的本地时间。 T3 */
        uint64_t Transmit_Timestamp = byteutils_read_timeStamp(packet, 40);
        /* FIXME: 先简单这样写吧 */
        rec_pts = Transmit_Timestamp;
        //logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "raop_rtp_mirror_thread_time Transmit_Timestamp = %llu", Transmit_Timestamp);
        if (first == 0) {
            first++;
        } else {

#ifdef _WIN32
            MUTEX_LOCK(raop_rtp_mirror->time_mutex);
            WaitForSingleObject(&raop_rtp_mirror->time_cond, 3000);
            MUTEX_UNLOCK(raop_rtp_mirror->time_mutex);
#else
            struct timeval now;
            struct timespec outtime;
            MUTEX_LOCK(raop_rtp_mirror->time_mutex);
            gettimeofday(&now, NULL);
            outtime.tv_sec = now.tv_sec + 3;
            outtime.tv_nsec = now.tv_usec * 1000;
            int ret = pthread_cond_timedwait(&raop_rtp_mirror->time_cond, &raop_rtp_mirror->time_mutex, &outtime);
            MUTEX_UNLOCK(raop_rtp_mirror->time_mutex);
#endif


        }
    }
    logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "Exiting UDP raop_rtp_mirror_thread_time thread");
    return 0;
}
//#define DUMP_H264

#define RAOP_PACKET_LEN 32768
/**
 * 镜像
 */
/* 从镜像 TCP 流里读满 size 字节，避免 recv 返回 -1 时 readstart 倒退造成死循环。
   ★ 套接字设了 SO_RCVTIMEO：超时(EAGAIN)不算断流，检查 running 后继续等，
   只有对端关闭、真出错或已经停止时才返回 -1 —— 既不丢帧，也不让 join 卡死 */
static int
mirror_recv_exact(raop_rtp_mirror_t *raop_rtp_mirror, int fd, unsigned char *buf, int size)
{
    int got = 0;
    while (got < size) {
        int r = recv(fd, buf + got, size - got, 0);
        if (r > 0) {
            got += r;
            continue;
        }
        if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            int running;
            MUTEX_LOCK(raop_rtp_mirror->run_mutex);
            running = raop_rtp_mirror->running;
            MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
            if (!running) {
                return -1;
            }
            continue;
        }
        return -1;
    }
    return 0;
}

static void
mirror_log_hex(logger_t *logger, const char *tag, const unsigned char *buf, int len)
{
    char hex[3 * 32 + 1];
    int n = len > 32 ? 32 : len;
    int i;
    for (i = 0; i < n; i++) {
        sprintf(hex + i * 3, "%02x ", buf[i]);
    }
    hex[n * 3] = '\0';
    logger_log(logger, LOGGER_INFO, "%s: %s", tag, hex);
}

static THREAD_RETVAL
raop_rtp_mirror_thread(void *arg)
{
    raop_rtp_mirror_t *raop_rtp_mirror = arg;
    int stream_fd = -1;
    unsigned char packet[128];
    memset(packet, 0 , 128);
    unsigned int readstart = 0;
    /* 统计：判断 iPhone 到底有没有在推视频、推了多少 */
    static unsigned long s_frames = 0;
    static unsigned long s_bytes = 0;
    static unsigned long s_bad_nal = 0;
    static unsigned long s_pkts = 0;
//    uint64_t pts_base = 0;
    uint64_t pts = 0;
    assert(raop_rtp_mirror);

#ifdef DUMP_H264
    /* C 解密的 */
    FILE* file = fopen("/sdcard/111.h264", "wb");
    /* 加密的源文件 */
    FILE* file_source = fopen("/sdcard/111.source", "wb");

    FILE* file_len = fopen("/sdcard/111.len", "wb");
#endif
    while (1) {
        fd_set rfds;
        struct timeval tv;
        int nfds, ret;
        MUTEX_LOCK(raop_rtp_mirror->run_mutex);
        if (!raop_rtp_mirror->running) {
            MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
            break;
        }
        MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
        /* Set timeout value to 5ms */
        tv.tv_sec = 0;
        tv.tv_usec = 5000;

        /* Get the correct nfds value and set rfds */
        FD_ZERO(&rfds);
        if (stream_fd == -1) {
            FD_SET(raop_rtp_mirror->mirror_data_sock, &rfds);
            nfds = raop_rtp_mirror->mirror_data_sock+1;
        } else {
            FD_SET(stream_fd, &rfds);
            nfds = stream_fd+1;
        }
        ret = select(nfds, &rfds, NULL, NULL, &tv);
        if (ret == 0) {
            /* Timeout happened */
            continue;
        } else if (ret == -1) {
            /* FIXME: Error happened */
            logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "Error in select");
            break;
        }
        if (stream_fd == -1 && FD_ISSET(raop_rtp_mirror->mirror_data_sock, &rfds)) {
            struct sockaddr_storage saddr;
            socklen_t saddrlen;

            logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "Accepting client");
            saddrlen = sizeof(saddr);
            stream_fd = accept(raop_rtp_mirror->mirror_data_sock, (struct sockaddr *)&saddr, &saddrlen);
            if (stream_fd == -1) {
                /* FIXME: Error happened */
                logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "Error in accept %d %s", errno, strerror(errno));
                goto stream_error;
            }
            s_frames = 0;
            s_bytes = 0;
            s_bad_nal = 0;
            /* ★ 数据流套接字设收超时，避免手机卡在半帧时 recv 永久阻塞，
               导致 stop 的 join 卡死整个 RTSP 线程（重连失效） */
            {
                struct timeval rcvto;
                rcvto.tv_sec = 0;
                rcvto.tv_usec = 500 * 1000;
                setsockopt(stream_fd, SOL_SOCKET, SO_RCVTIMEO, (const char *)&rcvto, sizeof(rcvto));
            }
            logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "Mirroring data stream connected, fd = %d", stream_fd);
        }
        if (stream_fd != -1 && FD_ISSET(stream_fd, &rfds)) {
            /* 读满 4 字节包长前缀（可能分多次到达） */
            if (mirror_recv_exact(raop_rtp_mirror, stream_fd, packet + readstart, 4 - readstart) < 0) {
                /* iOS 断开镜像数据流：关掉这条连接后继续等待下一次连接，
                   不能 break 退出线程 —— 否则 iPhone 重连的数据会一直堆在 accept 队列里没人读 */
                logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "TCP socket closed/error");
                goto stream_error;
            }
            readstart = 4;
            if ((packet[0] == 80 && packet[1] == 79 && packet[2] == 83 && packet[3] == 84) || (packet[0] == 71 && packet[1] == 69 && packet[2] == 84)) {
                /* POST或者GET */
                logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "handle http data");
            } else {
                /* 普通数据块：读满剩下的 124 字节头 */
                if (mirror_recv_exact(raop_rtp_mirror, stream_fd, packet + 4, 124) < 0) {
                    logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "mirror header recv failed");
                    goto stream_error;
                }
                readstart = 0;
                int payloadsize = byteutils_get_int(packet, 0);
                /* FIXME: 这里计算方式需要再确认 */
                short payloadtype = (short) (byteutils_get_short(packet, 4) & 0xff);
                short payloadoption = byteutils_get_short(packet, 6);

                /* 非法长度直接丢弃整条连接，避免 malloc(-1) 之类的崩溃 */
                if (payloadsize <= 0 || payloadsize > (16 * 1024 * 1024)) {
                    logger_log(raop_rtp_mirror->logger, LOGGER_ERR,
                               "mirror bad payloadsize = %d, payloadtype = %d", payloadsize, payloadtype);
                    goto stream_error;
                }

                /* ★ 前 12 个包打印头信息，确认 iOS 发的是什么类型/多大 */
                s_pkts++;
                if (s_pkts <= 12) {
                    mirror_log_hex(raop_rtp_mirror->logger, "mirror hdr", packet, 16);
                    logger_log(raop_rtp_mirror->logger, LOGGER_INFO,
                               "mirror pkt #%lu type = %d option = %d payloadsize = %d",
                               s_pkts, payloadtype, payloadoption, payloadsize);
                }

                /* 处理内容数据 */
                if (payloadtype == 0) {
                    uint64_t payloadntp = byteutils_get_long(packet, 8);
                    /* from 1970 */
                    //logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "video data ntp time = %llu", ntptopts(payloadntp));
                    /* 读取时间 */
//                    if (pts_base == 0) {
//                        pts_base = ntptopts(payloadntp);
//                    } else {
//                        pts =  ntptopts(payloadntp) - pts_base;
//                    }
                    /* 直接回调packet中的time，用于同步音频 */
                    pts =  ntptopts(payloadntp);
                    /* 这里是加密的数据 */
                    unsigned char* payload_in = malloc(payloadsize);
                    unsigned char* payload = malloc(payloadsize);
                    if (payload_in == NULL || payload == NULL) {
                        free(payload_in);
                        free(payload);
                        logger_log(raop_rtp_mirror->logger, LOGGER_ERR, "mirror video malloc failed, size = %d", payloadsize);
                        goto stream_error;
                    }
                    readstart = 0;
                    if (mirror_recv_exact(raop_rtp_mirror, stream_fd, payload_in, payloadsize) < 0) {
                        logger_log(raop_rtp_mirror->logger, LOGGER_ERR, "mirror video recv failed, payloadsize = %d", payloadsize);
                        free(payload_in);
                        free(payload);
                        goto stream_error;
                    }
                    /*logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "readstart = %d", readstart); */
#ifdef DUMP_H264
                    fwrite(payload_in, payloadsize, 1, file_source);
                    fwrite(&readstart, sizeof(readstart), 1, file_len);
#endif
                    /* 解密数据 */
                    int log_this_frame = (s_frames < 2);
                    if (log_this_frame) {
                        mirror_log_hex(raop_rtp_mirror->logger, "mirror raw  ", payload_in, 24);
                    }
                    if (raop_rtp_mirror->stream_encrypted < 0) {
                        /* ★ 判定这条流是否加密：明文的话前 4 字节是合法的 NAL 长度，
                           且第 5 字节是合法 NAL 类型；有些场景 iOS 不加密就直接发，
                           此时再做 AES 解密只会把数据解成乱码。 */
                        unsigned int first_len = ((unsigned int) payload_in[0] << 24) | ((unsigned int) payload_in[1] << 16)
                                               | ((unsigned int) payload_in[2] << 8) | (unsigned int) payload_in[3];
                        int nal_type = payloadsize > 4 ? (payload_in[4] & 0x1f) : 0;
                        int plain = (first_len > 0 && first_len <= (unsigned int) (payloadsize - 4)
                                     && nal_type >= 1 && nal_type <= 12);
                        raop_rtp_mirror->stream_encrypted = plain ? 2 : 1;
                        logger_log(raop_rtp_mirror->logger, LOGGER_INFO,
                                   "mirror stream %s (first_len = %u, nal_type = %d)",
                                   plain ? "PLAINTEXT" : "ENCRYPTED", first_len, nal_type);
                    }
                    if (raop_rtp_mirror->stream_encrypted == 2) {
                        memcpy(payload, payload_in, payloadsize);
                    } else {
                        mirror_buffer_decrypt(raop_rtp_mirror->buffer, payload_in, payload, payloadsize);
                    }
                    if (log_this_frame) {
                        mirror_log_hex(raop_rtp_mirror->logger, "mirror plain", payload, 24);
                    }
                    int nalu_size = 0;
                    int nalu_num = 0;
                    while (nalu_size + 4 <= payloadsize) {
                        int nc_len = (payload[nalu_size + 0] << 24) | (payload[nalu_size + 1] << 16) | (payload[nalu_size + 2] << 8) | (payload[nalu_size + 3]);
                        /* ★ nc_len 为 0/负数（尾部填充或解密异常）时必须退出，
                           否则 nalu_size 不前进 → 死循环把镜像线程彻底卡死（画面黑屏） */
                        if (nc_len <= 0 || nalu_size + 4 + nc_len > payloadsize) {
                            s_bad_nal++;
                            if (s_bad_nal <= 3) {
                                logger_log(raop_rtp_mirror->logger, LOGGER_INFO,
                                           "mirror nalu scan stop: nc_len = %d, offset = %d, payloadsize = %d, nalu_num = %d",
                                           nc_len, nalu_size, payloadsize, nalu_num);
                            }
                            break;
                        }
                        payload[nalu_size + 0] = 0;
                        payload[nalu_size + 1] = 0;
                        payload[nalu_size + 2] = 0;
                        payload[nalu_size + 3] = 1;
                        nalu_size += nc_len + 4;
                        nalu_num++;
                    }
                    if (nalu_num == 0) {
                        /* 一个完整 NAL 都没解析出来，这一帧没有意义，直接丢掉 */
                        if (s_bad_nal <= 3) {
                            logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "mirror drop frame, no nalu parsed, payloadsize = %d", payloadsize);
                        }
                        free(payload_in);
                        free(payload);
                        readstart = 0;
                        memset(packet, 0, 128);
                        continue;
                    }
                    //logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "nalu_size = %d, payloadsize = %d nalu_num = %d", nalu_size, payloadsize, nalu_num);

                    /* 写入文件 */
#ifdef DUMP_H264
                    fwrite(payload, payloadsize, 1, file);
#endif
                    h264_decode_struct h264_data;
                    h264_data.data_len = payloadsize;
                    h264_data.data = payload;
                    h264_data.frame_type = payload[4] & 0x1f;
                    h264_data.pts = pts;
                    raop_rtp_mirror->callbacks.video_process(raop_rtp_mirror->callbacks.cls, &h264_data);
                    free(payload_in);
                    s_frames++;
                    s_bytes += payloadsize;
                    if ((s_frames % 30) == 1) {
                        logger_log(raop_rtp_mirror->logger, LOGGER_INFO,
                                   "mirror video frame #%lu, size = %d, nalu = %d, total = %lu bytes, bad_nal = %lu",
                                   s_frames, payloadsize, nalu_num, s_bytes, s_bad_nal);
                    }
                } else if ((payloadtype & 255) == 1) {
                    float width_source = byteutils_get_float(packet, 40);
                    float height_source = byteutils_get_float(packet, 44);
                    float width = byteutils_get_float(packet, 56);
                    float height = byteutils_get_float(packet, 60);
                    logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "width_source = %f height_source = %f width = %f height = %f", width_source, height_source, width, height);
                    /*int mRotateMode = 0;

                    int p = payloadtype >> 8;
                    if (p == 4) {
                        mRotateMode = 1;
                    } else if (p == 7) {
                        mRotateMode = 3;
                    } else if (p != 0) {
                        mRotateMode = 2;
                    }*/

                    /* sps_pps 这块数据是没有加密的 */
                    unsigned char *payload = malloc(payloadsize);
                    if (payload == NULL || mirror_recv_exact(raop_rtp_mirror, stream_fd, payload, payloadsize) < 0) {
                        free(payload);
                        goto stream_error;
                    }
                    h264codec_t h264;
                    h264.version = payload[0];
                    h264.profile_high = payload[1];
                    h264.compatibility = payload[2];
                    h264.level = payload[3];
                    h264.reserved6andNAL = payload[4];
                    h264.reserved3andSPS = payload[5];
                    h264.lengthofSPS = (short) (((payload[6] & 255) << 8) + (payload[7] & 255));
                    logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "lengthofSPS = %d", h264.lengthofSPS);
                    h264.sequence = malloc(h264.lengthofSPS);
                    memcpy(h264.sequence, payload + 8, h264.lengthofSPS);
                    h264.numberOfPPS = payload[h264.lengthofSPS + 8];
                    h264.lengthofPPS = (short) (((payload[h264.lengthofSPS + 9] & 2040) + payload[h264.lengthofSPS + 10]) & 255);
                    h264.picture_parameter_set = malloc(h264.lengthofPPS);
                    logger_log(raop_rtp_mirror->logger, LOGGER_DEBUG, "lengthofPPS = %d", h264.lengthofPPS);
                    memcpy(h264.picture_parameter_set, payload + h264.lengthofSPS + 11, h264.lengthofPPS);
                    if (h264.lengthofSPS + h264.lengthofPPS < 102400) {
                        /* 复制spspps */
                        int sps_pps_len = (h264.lengthofSPS + h264.lengthofPPS) + 8;
                        unsigned char *sps_pps = malloc(sps_pps_len);
                        sps_pps[0] = 0;
                        sps_pps[1] = 0;
                        sps_pps[2] = 0;
                        sps_pps[3] = 1;
                        memcpy(sps_pps + 4, h264.sequence, h264.lengthofSPS);
                        sps_pps[h264.lengthofSPS + 4] = 0;
                        sps_pps[h264.lengthofSPS + 5] = 0;
                        sps_pps[h264.lengthofSPS + 6] = 0;
                        sps_pps[h264.lengthofSPS + 7] = 1;
                        memcpy(sps_pps + h264.lengthofSPS + 8, h264.picture_parameter_set, h264.lengthofPPS);
#ifdef DUMP_H264
                        fwrite(sps_pps, sps_pps_len, 1, file);
#endif
                        h264_decode_struct h264_data;
                        h264_data.data_len = sps_pps_len;
                        h264_data.data = sps_pps;
                        h264_data.width = (int) width;
                        h264_data.height = (int) height;
                        h264_data.pts = 0;
                        raop_rtp_mirror->callbacks.video_process(raop_rtp_mirror->callbacks.cls, &h264_data);
                    }
                    free(h264.picture_parameter_set);
                    free(h264.sequence);
                    free(payload);
                } else if (payloadtype == (short) 2) {
                    readstart = 0;
                    if (payloadsize > 0) {
                        unsigned char* payload_in = malloc(payloadsize);
                        if (payload_in == NULL) {
                            goto stream_error;
                        }
                        if (mirror_recv_exact(raop_rtp_mirror, stream_fd, payload_in, payloadsize) < 0) {
                            free(payload_in);
                            goto stream_error;
                        }
                        free(payload_in);
                    }
                } else if (payloadtype == (short) 4) {
                    readstart = 0;
                    if (payloadsize > 0) {
                        unsigned char* payload_in = malloc(payloadsize);
                        if (payload_in == NULL) {
                            goto stream_error;
                        }
                        if (mirror_recv_exact(raop_rtp_mirror, stream_fd, payload_in, payloadsize) < 0) {
                            free(payload_in);
                            goto stream_error;
                        }
                        free(payload_in);
                    }
                } else {
                    readstart = 0;
                    if (payloadsize > 0) {
                        unsigned char* payload_in = malloc(payloadsize);
                        if (payload_in == NULL) {
                            goto stream_error;
                        }
                        if (mirror_recv_exact(raop_rtp_mirror, stream_fd, payload_in, payloadsize) < 0) {
                            free(payload_in);
                            goto stream_error;
                        }
                        free(payload_in);
                    }
                }
            }
            memset(packet, 0 , 128);
            readstart = 0;
            continue;

        stream_error:
            /* 这条镜像流断了：关掉它，回到 select 继续等 iPhone 重连 */
            if (stream_fd != -1) {
                closesocket(stream_fd);
                stream_fd = -1;
            }
            memset(packet, 0, 128);
            readstart = 0;
            logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "mirror stream reset, waiting for reconnect");
        }
    }

    /* Close the stream file descriptor */
    if (stream_fd != -1) {
        closesocket(stream_fd);
    }
    logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "Exiting TCP raop_rtp_mirror_thread thread");
#ifdef DUMP_H264
    fclose(file);
    fclose(file_source);
    fclose(file_len);
#endif
    return 0;
}

void
raop_rtp_start_mirror(raop_rtp_mirror_t *raop_rtp_mirror, int use_udp, unsigned short * mirror_timing_lport,
                      unsigned short *mirror_data_lport)
{
    int use_ipv6 = 0;

    assert(raop_rtp_mirror);

    MUTEX_LOCK(raop_rtp_mirror->run_mutex);
    if (raop_rtp_mirror->running || !raop_rtp_mirror->joined) {
        MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
        return;
    }
    if (raop_rtp_mirror->remote_saddr.ss_family == AF_INET6) {
        use_ipv6 = 1;
    }
    use_ipv6 = 0;
    if (raop_rtp_init_mirror_sockets(raop_rtp_mirror, use_ipv6) < 0) {
        logger_log(raop_rtp_mirror->logger, LOGGER_INFO, "Initializing sockets failed");
        MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
        return;
    }
    if (mirror_timing_lport) *mirror_timing_lport = raop_rtp_mirror->mirror_timing_lport;
    if (mirror_data_lport) *mirror_data_lport = raop_rtp_mirror->mirror_data_lport;

    /* Create the thread and initialize running values */
    raop_rtp_mirror->running = 1;
    raop_rtp_mirror->joined = 0;

    THREAD_CREATE(raop_rtp_mirror->thread_mirror, raop_rtp_mirror_thread, raop_rtp_mirror);
    THREAD_CREATE(raop_rtp_mirror->thread_time, raop_rtp_mirror_thread_time, raop_rtp_mirror);
    MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
}

int
raop_rtp_mirror_is_running(raop_rtp_mirror_t *raop_rtp_mirror)
{
    int running;
    assert(raop_rtp_mirror);
    MUTEX_LOCK(raop_rtp_mirror->run_mutex);
    running = raop_rtp_mirror->running || !raop_rtp_mirror->joined;
    MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
    return running;
}

void raop_rtp_mirror_stop(raop_rtp_mirror_t *raop_rtp_mirror) {
    assert(raop_rtp_mirror);

    /* Check that we are running and thread is not
     * joined (should never be while still running) */
    MUTEX_LOCK(raop_rtp_mirror->run_mutex);
    if (!raop_rtp_mirror->running || raop_rtp_mirror->joined) {
        MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
        return;
    }
    raop_rtp_mirror->running = 0;
    MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);

    /* ★ 唤醒可能阻塞在 recvfrom 上的计时线程（UDP 关不掉对端，只能 shutdown），
       否则 THREAD_JOIN 会永久阻塞在调用者（httpd 线程）身上，
       导致 RTSP 服务不再 accept，iPhone 断开后无法重连 */
    if (raop_rtp_mirror->mirror_time_sock != -1) {
        shutdown(raop_rtp_mirror->mirror_time_sock, SHUT_RDWR);
    }

    /* Join the thread */
    THREAD_JOIN(raop_rtp_mirror->thread_mirror);

    MUTEX_LOCK(raop_rtp_mirror->time_mutex);
    COND_SIGNAL(raop_rtp_mirror->time_cond);
    MUTEX_UNLOCK(raop_rtp_mirror->time_mutex);

    THREAD_JOIN(raop_rtp_mirror->thread_time);
    if (raop_rtp_mirror->mirror_data_sock != -1) closesocket(raop_rtp_mirror->mirror_data_sock);
    if (raop_rtp_mirror->mirror_time_sock != -1) closesocket(raop_rtp_mirror->mirror_time_sock);

    /* Mark thread as joined */
    MUTEX_LOCK(raop_rtp_mirror->run_mutex);
    raop_rtp_mirror->joined = 1;
    MUTEX_UNLOCK(raop_rtp_mirror->run_mutex);
}

void raop_rtp_mirror_destroy(raop_rtp_mirror_t *raop_rtp_mirror) {
    if (raop_rtp_mirror) {
        raop_rtp_mirror_stop(raop_rtp_mirror);
        MUTEX_DESTROY(raop_rtp_mirror->run_mutex);
        MUTEX_DESTROY(raop_rtp_mirror->time_mutex);
        COND_DESTROY(raop_rtp_mirror->time_cond);
        mirror_buffer_destroy(raop_rtp_mirror->buffer);
    }
}

static int
raop_rtp_init_mirror_sockets(raop_rtp_mirror_t *raop_rtp_mirror, int use_ipv6)
{
    int dsock = -1, tsock = -1;
    unsigned short tport = 0, dport = 0;

    assert(raop_rtp_mirror);

    dsock = netutils_init_socket(&dport, use_ipv6, 0);
    tsock = netutils_init_socket(&tport, use_ipv6, 1);
    if (dsock == -1 || tsock == -1) {
        goto sockets_cleanup;
    }

    /* ★ 时间包套接字必须设收超时：手机停止回 NTP 包后 recvfrom 会永久阻塞，
       raop_rtp_mirror_stop 里的 THREAD_JOIN 就会把整个 RTSP/HTTP 线程卡死，
       表现为「断开镜像后再也连不上，只能重启 App」 */
    {
        struct timeval rcvto;
        rcvto.tv_sec = 0;
        rcvto.tv_usec = 200 * 1000;
        setsockopt(tsock, SOL_SOCKET, SO_RCVTIMEO, (const char *)&rcvto, sizeof(rcvto));
    }

    /* Listen to the data socket if using TCP */
    if (listen(dsock, 1) < 0)
        goto sockets_cleanup;


    /* Set socket descriptors */
    raop_rtp_mirror->mirror_data_sock = dsock;
    raop_rtp_mirror->mirror_time_sock = tsock;

    /* Set port values */
    raop_rtp_mirror->mirror_data_lport = dport;
    raop_rtp_mirror->mirror_timing_lport = tport;
    return 0;

    sockets_cleanup:
    if (tsock != -1) closesocket(tsock);
    if (dsock != -1) closesocket(dsock);
    return -1;
}