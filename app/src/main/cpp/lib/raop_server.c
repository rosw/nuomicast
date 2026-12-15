/*
 * MIT License
 *
 * Copyright (c) 2019 dsafa22, All Rights Reserved.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

#include "raop_server.h"
#include "log.h"
#include "dnssd.h"
#include "logger.h"
#include "raop.h"
#include <malloc.h>
#include <math.h>
#include "threads.h"

static void *
audio_init(void *cls)
{
    audio_session_t *session;
    session = (audio_session_t *)calloc(1, sizeof(audio_session_t));
    session->volume = 1.0f;
    return session;
}
static void
audio_destroy(void *cls, void *opaque)
{
    audio_session_t *session = (audio_session_t *)opaque;
    free(session);
}
// 处理音量变化
static void
audio_set_volume(void *cls, void *opaque, float volume)
{
    audio_session_t *session = (audio_session_t *)opaque;
    session->volume = powf(10.0, 0.05 * volume);
}

static void
log_callback(void *cls, int level, const char *msg) {
    switch (level) {
        case LOGGER_DEBUG: {
            LOGD("%s", msg);
            break;
        }
        case LOGGER_WARNING: {
            LOGW("%s", msg);
            break;
        }
        case LOGGER_INFO: {
            LOGI("%s", msg);
            break;
        }
        case LOGGER_ERR: {
            LOGE("%s", msg);
            break;
        }
        default:break;
    }
}

struct raop_server_s {
    raop_t* raop;
    dnssd_t* dnssd;
    int running;
    mutex_handle_t run_mutex;
};

raop_server_t*
raop_server_init(void *cls, audio_data_callback audio_callback, video_data_callback video_callback,
                 play_url_callback play_callback, airplay_control_callback control_callback)
{
    raop_server_t* raop_server;
    raop_server = (raop_server_t* ) calloc(1, sizeof(raop_server_t));
    if (!raop_server) {
        return NULL;
    }
    raop_callbacks_t raop_cbs;
    memset(&raop_cbs, 0, sizeof(raop_cbs));
    raop_cbs.cls = cls;
    raop_cbs.audio_init = audio_init;
    raop_cbs.audio_process = audio_callback;
    raop_cbs.audio_destroy = audio_destroy;
    raop_cbs.audio_set_volume = audio_set_volume;
    raop_cbs.video_process = video_callback;
    raop_cbs.play_process = play_callback;
    raop_cbs.control_process = control_callback;
    raop_server->raop = raop_init(10, &raop_cbs);
    if (raop_server->raop == NULL) {
        LOGE("raop = NULL");
        free(raop_server);
        return NULL;
    } else {
        LOGD("raop init success");
    }
    raop_set_log_callback(raop_server->raop, log_callback, NULL);
    raop_set_log_level(raop_server->raop, RAOP_LOG_DEBUG);
    raop_server->running = 0;
    MUTEX_CREATE(raop_server->run_mutex);
    return raop_server;
}

int
raop_server_start(raop_server_t* raop_server, const char* device_name, char* hw_addr, int hw_addr_len)
{
    MUTEX_LOCK(raop_server->run_mutex);
    if (raop_server->running) {
        MUTEX_UNLOCK(raop_server->run_mutex);
        return 0;
    }
    unsigned short port = 0;
    /* ★ 优先用固定端口。之前 port=0 让系统随机分配，每次重启 App 端口都会变；
       而 iOS 会把 Bonjour 记录缓存很久（TTL 75 分钟），缓存里旧端口的 _airplay 记录
       没人应答，视频连接就直接失败 —— 现象是"App 内点投屏毫无反应，只有 RAOP 音频连上"。
       固定端口后重启不会让 iOS 的缓存失效。 */
    {
        static const unsigned short try_ports[] = { 5000, 5001, 5002, 5003, 7000, 7001 };
        int i, started = -1;
        for (i = 0; i < (int)(sizeof(try_ports) / sizeof(try_ports[0])); i++) {
            unsigned short p = try_ports[i];
            /* 注意 raop_start/httpd_start 成功返回 1（0 表示"已在运行"），失败返回 -1/-2 */
            if (raop_start(raop_server->raop, &p) > 0) {
                port = p;
                started = 0;
                break;
            }
        }
        if (started != 0) {
            port = 0;   /* 固定端口全被占用 → 退回系统随机端口 */
            raop_start(raop_server->raop, &port);
        }
    }
    raop_set_port(raop_server->raop, port);
    /* 记住真实设备名：/info 应答里的 name 要用它，否则 iOS 连上后显示 AppleTV */
    raop_set_device_name(raop_server->raop, device_name);
    /* 把 MAC 作为 deviceID：/server-info 的 deviceID 必须和 mDNS TXT 里的 deviceid 一致，
       否则 iOS 会认为这是两台设备，App 内投屏握手直接失败 */
    if (hw_addr && hw_addr_len >= 6) {
        char mac[32];
        snprintf(mac, sizeof(mac), "%02X:%02X:%02X:%02X:%02X:%02X",
                 (unsigned char) hw_addr[0], (unsigned char) hw_addr[1],
                 (unsigned char) hw_addr[2], (unsigned char) hw_addr[3],
                 (unsigned char) hw_addr[4], (unsigned char) hw_addr[5]);
        raop_set_device_id(raop_server->raop, mac);
    }
    int error;
    raop_server->dnssd = dnssd_init(device_name, hw_addr, hw_addr_len, &error);
    if (raop_server->dnssd == NULL) {
        LOGD("dnssd init error = %d", error);
        raop_stop(raop_server->raop);
        MUTEX_UNLOCK(raop_server->run_mutex);
        return RAOP_SERVER_ERROR_DNSSD_INIT;
    }
    int err = dnssd_register_raop(raop_server->dnssd, port);
    if (err == DNSSD_ERROR_NOERROR) {
        dnssd_register_airplay(raop_server->dnssd, port + 1);
    } else {
        // ★ mDNS 注册失败（老电视盒子无 /dev/socket/mdnsd）→ 不影响 RAOP 监听
        // Java 层用 jmdns 接管 mDNS 广播，原生层只管 RAOP RTSP 端口
        LOGW("dnssd_register_raop failed (err=%d, no mdnsd daemon?), "
             "continue RAOP without native mDNS — Java jmdns will handle it", err);
        dnssd_destroy(raop_server->dnssd);
        raop_server->dnssd = NULL;
    }

    LOGD("raop port = %d, airplay port = %d", port, port + 1);
    raop_server->running = 1;
    MUTEX_UNLOCK(raop_server->run_mutex);
    return RAOP_SERVER_NOERROR;
}

int
raop_server_is_running(raop_server_t *raop_server)
{
    int running;
    MUTEX_LOCK(raop_server->run_mutex);
    running = raop_server->running;
    MUTEX_UNLOCK(raop_server->run_mutex);
    return running;
}

int
raop_server_get_port(raop_server_t* raop_server)
{
    return raop_get_port(raop_server->raop);
}

void
raop_server_set_playback_state(raop_server_t *raop_server, double position,
                               double duration)
{
    if (raop_server && raop_server->raop) {
        raop_set_playback_state(raop_server->raop, position, duration);
    }
}

void*
raop_server_get_cls(raop_server_t* raop_server)
{
    raop_get_callback_cls(raop_server->raop);
}

void
raop_server_stop(raop_server_t* raop_server)
{
    MUTEX_LOCK(raop_server->run_mutex);
    if (!raop_server->running) {
        MUTEX_UNLOCK(raop_server->run_mutex);
        return;
    }
    raop_server->running = 0;
    raop_stop(raop_server->raop);
    dnssd_unregister_raop(raop_server->dnssd);
    dnssd_unregister_airplay(raop_server->dnssd);
    dnssd_destroy(raop_server->dnssd);
    MUTEX_UNLOCK(raop_server->run_mutex);
}

void
raop_server_destroy(raop_server_t* raop_server)
{
    raop_server_stop(raop_server);
    MUTEX_DESTROY(raop_server->run_mutex);
    raop_destroy(raop_server->raop);
    free(raop_server);
}
