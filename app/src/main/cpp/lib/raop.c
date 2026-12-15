/**
 *  Copyright (C) 2011-2012  Juho Vähä-Herttua
 *
 *  This library is free software; you can redistribute it and/or
 *  modify it under the terms of the GNU Lesser General Public
 *  License as published by the Free Software Foundation; either
 *  version 2.1 of the License, or (at your option) any later version.
 *
 *  This library is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 *  Lesser General Public License for more details.
 */

#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <assert.h>
#include <time.h>

#include "raop.h"
#include "raop_rtp.h"
#include "raop_rtp.h"
#include "pairing.h"
#include "httpd.h"

#include "global.h"
#include "fairplay.h"
#include "netutils.h"
#include "logger.h"
#include "compat.h"
#include "raop_rtp_mirror.h"
#include "threads.h"

struct raop_s {
	/* Callbacks for audio */
	raop_callbacks_t callbacks;

	/* Logger instance */
	logger_t *logger;

	/* Pairing, HTTP daemon and RSA key */
	pairing_t *pairing;
	httpd_t *httpd;

    unsigned short port;

	/* 真实设备名（"糯米44" 之类），/info plist 里的 name 用它，不能写死 AppleTV */
	char device_name[128];

	/* 设备 MAC（如 C0:D2:F3:D5:DD:40），/server-info 的 deviceID 用它 */
	char device_id[32];

	/* iOS 可能在不同 TCP 连接上做 pair-verify 和 RTSP SETUP，
	   所以 ecdh_secret 要在 raop 级别共享，否则 SETUP 连接上取到的是全 0 */
	unsigned char ecdh_secret[32];
	int ecdh_secret_valid;

	/* AirPlay Video 播放状态：iOS 会不停 GET /playback-info 轮询，
	   拿不到合法 plist 就认为播放失败，随后发 /rate 0 + /stop 收场 */
	double play_rate;       /* 当前倍速，0=暂停 */
	double play_position;   /* 上一次确定的位置（秒） */
	double play_duration;   /* ExoPlayer 实际时长（秒），0=未知 */
	double play_start_pos;  /* 本次 /play 请求的 Start-Position（秒） */
	int play_ready;         /* ExoPlayer 已 prepared 且拿到有效时长 */
	time_t play_timestamp;  /* 上一次确定位置的时间点 */
	time_t play_start_time; /* 最近一次 POST /play 的时间点（用于忽略旧会话迟到的 TEARDOWN） */
	/* ★ 区分"手机熄屏/切后台"和"用户主动停止投屏"：
	   熄屏时 iPhone 的拆除序列是 /rate 0 → /action(playlistRemove) → /stop → TEARDOWN(2s后)，
	   而切换设备只有 /rate 0 → TEARDOWN（没有 /stop）。
	   所以 /stop 若紧跟 /rate 0，判定为熄屏，不停电视。 */
	time_t rate0_time;      /* 最近一次 POST /rate?value=0 的时间点 */
	time_t bg_stop_time;    /* 熄屏导致的 /stop 时间点（之后的 TEARDOWN 一并忽略） */
	time_t manual_pause_time; /* /command 明确下发暂停的时间点，不能被熄屏恢复逻辑覆盖 */
	time_t pause_action_time; /* /rate 0 后的 playlistRemove：无 /stop 时是手动暂停候选 */
	mutex_handle_t playback_mutex; /* HTTP 线程与 Java JNI 线程共同访问播放状态 */
};

struct raop_conn_s {
	raop_t *raop;
	raop_rtp_t *raop_rtp;
	raop_rtp_mirror_t *raop_rtp_mirror;
	fairplay_t *fairplay;
	pairing_session_t *pairing;
	unsigned char *local;
	int locallen;

	unsigned char *remote;
	int remotelen;

};
typedef struct raop_conn_s raop_conn_t;

#include "raop_handlers.h"

static void *
conn_init(void *opaque, unsigned char *local, int locallen, unsigned char *remote, int remotelen)
{
	raop_t *raop = opaque;
	raop_conn_t *conn;

	assert(raop);

	conn = calloc(1, sizeof(raop_conn_t));
	if (!conn) {
		return NULL;
	}
	conn->raop = raop;
	conn->raop_rtp = NULL;
	conn->fairplay = fairplay_init(raop->logger);
	if (!conn->fairplay) {
		free(conn);
		return NULL;
	}
	conn->pairing = pairing_session_init(raop->pairing);
	if (!conn->pairing) {
		fairplay_destroy(conn->fairplay);
		free(conn);
		return NULL;
	}

	if (locallen == 4) {
		logger_log(conn->raop->logger, LOGGER_INFO,
		           "Local: %d.%d.%d.%d",
		           local[0], local[1], local[2], local[3]);
	} else if (locallen == 16) {
		logger_log(conn->raop->logger, LOGGER_INFO,
		           "Local: %02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x",
		           local[0], local[1], local[2], local[3], local[4], local[5], local[6], local[7],
		           local[8], local[9], local[10], local[11], local[12], local[13], local[14], local[15]);
	}
	if (remotelen == 4) {
		logger_log(conn->raop->logger, LOGGER_INFO,
		           "Remote: %d.%d.%d.%d",
		           remote[0], remote[1], remote[2], remote[3]);
	} else if (remotelen == 16) {
		logger_log(conn->raop->logger, LOGGER_INFO,
		           "Remote: %02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x:%02x%02x",
		           remote[0], remote[1], remote[2], remote[3], remote[4], remote[5], remote[6], remote[7],
		           remote[8], remote[9], remote[10], remote[11], remote[12], remote[13], remote[14], remote[15]);
	}

	conn->local = malloc(locallen);
	assert(conn->local);
	memcpy(conn->local, local, locallen);

	conn->remote = malloc(remotelen);
	assert(conn->remote);
	memcpy(conn->remote, remote, remotelen);

	conn->locallen = locallen;
	conn->remotelen = remotelen;

	return conn;
}

static void
conn_request(void *ptr, http_request_t *request, http_response_t **response)
{
	raop_conn_t *conn = ptr;
    logger_log(conn->raop->logger, LOGGER_DEBUG, "conn_request");
	const char *method;
	const char *url;
	const char *cseq;

	char *response_data = NULL;
	int response_datalen = 0;

	method = http_request_get_method(request);
	url = http_request_get_url(request);
	cseq = http_request_get_header(request, "CSeq");
	/* ★ 不能因为缺少 CSeq 就丢弃请求 —— iOS 的 AirPlay 2 控制通道发的是普通 HTTP
	   （GET /server-info、POST /pair-setup 等），没有 CSeq 头，之前全被静默丢掉，
	   表现就是"App 里点投屏毫无反应" */
	if (!method) {
		return;
	}

	/* ★ /reverse 是事件通道，必须回 101 Switching Protocols（200 会让 iOS 认为
	   事件通道没建起来，进而放弃整次投屏） */
	if (!strcmp(method, "POST") && !strcmp(url, "/reverse")) {
		*response = http_response_init("HTTP/1.1", 101, "Switching Protocols");
	} else {
		/* ★ 按请求的协议版本回：AirPlay Video 的 /server-info、/play 都是 HTTP/1.1，
		   统一回 RTSP/1.0 会让 iOS 判定连接不可复用，于是另开连接并空等 30 秒才重试
		   （现象就是"隔好久才出画面"）。带 CSeq 的是 RTSP 请求，其余按 HTTP/1.1 回。 */
		*response = http_response_init(cseq ? "RTSP/1.0" : "HTTP/1.1", 200, "OK");
	}

	if (cseq) {
		http_response_add_header(*response, "CSeq", cseq);
	}
	http_response_add_header(*response, "Server", "AirTunes/220.68");
	/* ★ Date + Session 是协议要求项（缺了 sender 行为会变），Session 在一个会话内不能变 */
	{
		char datebuf[64];
		time_t now = time(NULL);
		struct tm tmv;
		gmtime_r(&now, &tmv);
		strftime(datebuf, sizeof(datebuf), "%a, %d %b %Y %H:%M:%S GMT", &tmv);
		http_response_add_header(*response, "Date", datebuf);
		http_response_add_header(*response, "Session", "CAFEBABE");
	}
	/* ★ 非 101 的响应显式声明 keep-alive，让 iOS 敢在同一条连接上继续发后续请求
	   （否则它会认为连接用完即关，另开连接并空等 30 秒） */
	if (!(method && url &&
	      ((!strcmp(method, "POST") && !strcmp(url, "/reverse")) ||
	       !strcmp(method, "TEARDOWN")))) {
		http_response_add_header(*response, "Connection", "keep-alive");
	}

	logger_log(conn->raop->logger, LOGGER_DEBUG, "Handling request %s with URL %s", method, url);
	raop_handler_t handler = NULL;
	if (!strcmp(method, "GET") && !strcmp(url, "/info")) {
		handler = &raop_handler_info;
	} else if (!strcmp(method, "POST") && !strcmp(url, "/play")) {
		handler = &raop_handler_play;
	} else if (!strcmp(method, "GET") && !strncmp(url, "/server-info", 12)) {
		/* ★ AirPlay Video 能力查询：iOS 拿不到这个接口就把设备当"只支持音频"，
		   于是 App 内投屏只推音频没有画面 */
		handler = &raop_handler_serverinfo;
	} else if (!strcmp(method, "POST") && !strcmp(url, "/reverse")) {
		/* AirPlay Video 事件通道 */
		handler = &raop_handler_reverse;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/scrub", 6)) {
		handler = &raop_handler_scrub;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/rate", 5)) {
		handler = &raop_handler_rate;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/stop", 5)) {
		handler = &raop_handler_stop;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/setProperty", 12)) {
		handler = &raop_handler_set_property;
	} else if (!strcmp(method, "PUT") && !strncmp(url, "/setProperty", 12)) {
		/* iOS 投屏后会发 PUT /setProperty?actionAtItemEnd / ?forwardEndTime /
		   ?reverseEndTime，之前全是 UNHANDLED，回 200 空即可 */
		handler = &raop_handler_set_property;
	} else if ((!strcmp(method, "GET") || !strcmp(method, "POST")) &&
	           !strncmp(url, "/playback-info", 14)) {
		/* iOS 轮询播放状态，必须回合法 plist，否则 sender 会 /rate 0 + /stop */
		handler = &raop_handler_playbackinfo;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/command", 8)) {
		/* Now Playing 的明确播放/暂停命令，优先于自动熄屏产生的 /rate 序列 */
		handler = &raop_handler_command;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/action", 7)) {
		handler = &raop_handler_action;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/audioMode", 10)) {
		/* iOS 建音频会话时会反复发它，之前 UNHANDLED */
		handler = &raop_handler_audio_mode;
	} else if ((!strcmp(method, "POST") || !strcmp(method, "GET")) &&
	           !strncmp(url, "/getProperty", 12)) {
		handler = &raop_handler_get_property;
	} else if (!strcmp(method, "POST") && !strcmp(url, "/pair-setup")) {
		handler = &raop_handler_pairsetup;
	} else if (!strcmp(method, "POST") && !strcmp(url, "/pair-verify")) {
		handler = &raop_handler_pairverify;
	} else if (!strcmp(method, "POST") && !strcmp(url, "/fp-setup")) {
		handler = &raop_handler_fpsetup;
	} else if (!strcmp(method, "POST") && !strncmp(url, "/fp-setup2", 10)) {
		handler = &raop_handler_fpsetup2;
	} else if (!strcmp(method, "OPTIONS")) {
		handler = &raop_handler_options;
	} else if (!strcmp(method, "SETUP")) {
		handler = &raop_handler_setup;
	} else if (!strcmp(method, "GET_PARAMETER")) {
		handler = &raop_handler_get_parameter;
	} else if (!strcmp(method, "SET_PARAMETER")) {
		handler = &raop_handler_set_parameter;
	} else if (!strcmp(method, "POST") && !strcmp(url, "/feedback")) {
		handler = &raop_handler_feedback;
	} else if (!strcmp(method, "RECORD")) {
        handler = &raop_handler_record;
	} else if (!strcmp(method, "FLUSH")) {
		const char *rtpinfo;
		int next_seq = -1;

		rtpinfo = http_request_get_header(request, "RTP-Info");
		if (rtpinfo) {
			logger_log(conn->raop->logger, LOGGER_INFO, "Flush with RTP-Info: %s", rtpinfo);
			if (!strncmp(rtpinfo, "seq=", 4)) {
				next_seq = strtol(rtpinfo+4, NULL, 10);
			}
		}
		if (conn->raop_rtp) {
			raop_rtp_flush(conn->raop_rtp, next_seq);
		} else {
			logger_log(conn->raop->logger, LOGGER_WARNING, "RAOP not initialized at FLUSH");
		}
	} else if (!strcmp(method, "TEARDOWN")) {
		http_response_add_header(*response, "Connection", "close");
        handler = &raop_handler_teardown;
	}
	if (handler != NULL) {
		handler(conn, request, *response, &response_data, &response_datalen);
	} else {
		/* ★ 未知请求一定要打出来：iOS 的 AirPlay 2 视频会先发一些我们没实现的接口，
		   只有看到具体的 method/URL 才能判断它到底在哪一步放弃 */
		logger_log(conn->raop->logger, LOGGER_WARNING,
		           "UNHANDLED request: %s %s", method, url ? url : "(null)");
	}
	http_response_finish(*response, response_data, response_datalen);
	if (response_data) {
		free(response_data);
		response_data = NULL;
		response_datalen = 0;
	}
}

static void
conn_destroy(void *ptr)
{
	raop_conn_t *conn = ptr;

	if (conn->raop_rtp) {
		/* This is done in case TEARDOWN was not called */
		raop_rtp_destroy(conn->raop_rtp);
	}
    if (conn->raop_rtp_mirror) {
        /* This is done in case TEARDOWN was not called */
        raop_rtp_mirror_destroy(conn->raop_rtp_mirror);
    }
	free(conn->local);
	free(conn->remote);
	pairing_session_destroy(conn->pairing);
	fairplay_destroy(conn->fairplay);
	free(conn);
}

raop_t *
raop_init(int max_clients, raop_callbacks_t *callbacks)
{
	raop_t *raop;
	pairing_t *pairing;
	httpd_t *httpd;
	httpd_callbacks_t httpd_cbs;

	assert(callbacks);
	assert(max_clients > 0);
	assert(max_clients < 100);

	/* Initialize the network */
	if (netutils_init() < 0) {
		return NULL;
	}

	/* Validate the callbacks structure */
	if (!callbacks->audio_init ||
		!callbacks->audio_process ||
		!callbacks->audio_destroy) {
		return NULL;
	}

	/* Allocate the raop_t structure */
	raop = calloc(1, sizeof(raop_t));
	if (!raop) {
		return NULL;
	}
	MUTEX_CREATE(raop->playback_mutex);

	/* Initialize the logger */
	raop->logger = logger_init();
	pairing = pairing_init_generate();
	if (!pairing) {
		free(raop);
		return NULL;
	}

	/* Set HTTP callbacks to our handlers */
	memset(&httpd_cbs, 0, sizeof(httpd_cbs));
	httpd_cbs.opaque = raop;
	httpd_cbs.conn_init = &conn_init;
	httpd_cbs.conn_request = &conn_request;
	httpd_cbs.conn_destroy = &conn_destroy;

	/* Initialize the http daemon */
	httpd = httpd_init(raop->logger, &httpd_cbs, max_clients);
	if (!httpd) {
		pairing_destroy(pairing);
		free(raop);
		return NULL;
	}
	/* Copy callbacks structure */
	memcpy(&raop->callbacks, callbacks, sizeof(raop_callbacks_t));
	raop->pairing = pairing;
	raop->httpd = httpd;
	return raop;
}

void
raop_destroy(raop_t *raop)
{
	if (raop) {
		raop_stop(raop);

		pairing_destroy(raop->pairing);
		httpd_destroy(raop->httpd);
		logger_destroy(raop->logger);
		MUTEX_DESTROY(raop->playback_mutex);
		free(raop);

		/* Cleanup the network */
		netutils_cleanup();
	}
}

int
raop_is_running(raop_t *raop)
{
	assert(raop);

	return httpd_is_running(raop->httpd);
}

void
raop_set_log_level(raop_t *raop, int level)
{
	assert(raop);

	logger_set_level(raop->logger, level);
}

void
raop_set_port(raop_t *raop, unsigned short port)
{
    assert(raop);
    raop->port = port;
}

unsigned short
raop_get_port(raop_t *raop)
{
    assert(raop);
    return raop->port;
}

void
raop_set_device_name(raop_t *raop, const char *name)
{
    assert(raop);
    if (!name) {
        return;
    }
    strncpy(raop->device_name, name, sizeof(raop->device_name) - 1);
    raop->device_name[sizeof(raop->device_name) - 1] = '\0';
}

const char *
raop_get_device_name(raop_t *raop)
{
    assert(raop);
    return raop->device_name;
}

void
raop_set_device_id(raop_t *raop, const char *device_id)
{
    assert(raop);
    if (!device_id) {
        return;
    }
    strncpy(raop->device_id, device_id, sizeof(raop->device_id) - 1);
    raop->device_id[sizeof(raop->device_id) - 1] = '\0';
}

const char *
raop_get_device_id(raop_t *raop)
{
    assert(raop);
    return raop->device_id;
}

void *
raop_get_callback_cls(raop_t *raop)
{
    assert(raop);
    return raop->callbacks.cls;
}

void
raop_set_playback_state(raop_t *raop, double position, double duration)
{
	assert(raop);
	MUTEX_LOCK(raop->playback_mutex);
	if (position >= 0.0) {
		raop->play_position = position;
	}
	if (duration > 0.0) {
		raop->play_duration = duration;
		raop->play_ready = 1;
	}
	raop->play_timestamp = time(NULL);
	MUTEX_UNLOCK(raop->playback_mutex);
}

void
raop_set_log_callback(raop_t *raop, raop_log_callback_t callback, void *cls)
{
	assert(raop);

	logger_set_callback(raop->logger, callback, cls);
}

int
raop_start(raop_t *raop, unsigned short *port)
{
	assert(raop);
	assert(port);
	return httpd_start(raop->httpd, port);
}

void
raop_stop(raop_t *raop)
{
	assert(raop);
	httpd_stop(raop->httpd);
}

