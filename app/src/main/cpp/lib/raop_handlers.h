/**
 *  Copyright (C) 2018  Juho Vähä-Herttua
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

#include "plist/plist/plist.h"
#include <ctype.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
/* This file should be only included from raop.c as it defines static handler
 * functions and depends on raop internals */

typedef void (*raop_handler_t)(raop_conn_t *, http_request_t *,
                               http_response_t *, char **, int *);

/* 播放位置估算（定义在 /play 之后，这里先声明，供 /rate、/scrub 使用） */
static double raop_current_position(raop_conn_t *conn);

static void
raop_handler_info(raop_conn_t *conn,
					   http_request_t *request, http_response_t *response,
					   char **response_data, int *response_datalen)
{
	const char *data;
	int datalen;
	data = http_request_get_data(request, &datalen);

	char info[] = {0x62,0x70,0x6c,0x69,0x73,0x74,0x30,0x30,0x10,0x0e,0x12,0x01,0xff,0xff,0xfc,0x59
			,0x61,0x75,0x64,0x69,0x6f,0x54,0x79,0x70,0x65,0xdf,0x10,0x0f,0x01,0x03,0x05,0x07
			,0x08,0x0a,0x0c,0x0e,0x0f,0x11,0x1b,0x24,0x26,0x28,0x2a,0x02,0x04,0x06,0x06,0x09
			,0x0b,0x0d,0x0d,0x10,0x12,0x1c,0x25,0x27,0x29,0x2b,0x54,0x74,0x79,0x70,0x65,0x58
			,0x64,0x69,0x73,0x70,0x6c,0x61,0x79,0x73,0x54,0x75,0x75,0x69,0x64,0x5f,0x10,0x11
			,0x61,0x75,0x64,0x69,0x6f,0x49,0x6e,0x70,0x75,0x74,0x46,0x6f,0x72,0x6d,0x61,0x74
			,0x73,0x58,0x66,0x65,0x61,0x74,0x75,0x72,0x65,0x73,0x5b,0x72,0x65,0x66,0x72,0x65
			,0x73,0x68,0x52,0x61,0x74,0x65,0xd4,0x1e,0x20,0x22,0x16,0x1f,0x21,0x21,0x1a,0x5f
			,0x10,0x11,0x61,0x61,0x3a,0x35,0x34,0x3a,0x30,0x31,0x3a,0x61,0x66,0x3a,0x63,0x33
			,0x3a,0x63,0x31,0x10,0x1e,0x10,0x64,0x55,0x6d,0x6f,0x64,0x65,0x6c,0x10,0x3c,0x56
			,0x68,0x65,0x69,0x67,0x68,0x74,0x5a,0x41,0x70,0x70,0x6c,0x65,0x54,0x56,0x32,0x2c
			,0x31,0x5d,0x73,0x6f,0x75,0x72,0x63,0x65,0x56,0x65,0x72,0x73,0x69,0x6f,0x6e,0x5f
			,0x10,0x11,0x6b,0x65,0x65,0x70,0x41,0x6c,0x69,0x76,0x65,0x4c,0x6f,0x77,0x50,0x6f
			,0x77,0x65,0x72,0xdc,0x2d,0x2f,0x31,0x32,0x33,0x34,0x35,0x36,0x28,0x39,0x3b,0x3c
			,0x2e,0x30,0x21,0x21,0x21,0x30,0x2e,0x37,0x38,0x3a,0x21,0x3d,0x5d,0x77,0x69,0x64
			,0x74,0x68,0x50,0x68,0x79,0x73,0x69,0x63,0x61,0x6c,0x56,0x32,0x32,0x30,0x2e,0x36
			,0x38,0xd3,0x14,0x16,0x18,0x15,0x17,0x15,0x5b,0x6f,0x76,0x65,0x72,0x73,0x63,0x61
			,0x6e,0x6e,0x65,0x64,0x5b,0x77,0x69,0x64,0x74,0x68,0x50,0x69,0x78,0x65,0x6c,0x73
			,0x4f,0x10,0x20,0xb0,0x77,0x27,0xd6,0xf6,0xcd,0x6e,0x08,0xb5,0x8e,0xde,0x52,0x5e
			,0xc3,0xcd,0xea,0xa2,0x52,0xad,0x9f,0x68,0x3f,0xeb,0x21,0x2e,0xf8,0xa2,0x05,0x24
			,0x65,0x54,0xe7,0x5a,0x6d,0x61,0x63,0x41,0x64,0x64,0x72,0x65,0x73,0x73,0x10,0x02
			,0xa1,0x2c,0x10,0x04,0xa2,0x13,0x19,0x5c,0x61,0x75,0x64,0x69,0x6f,0x46,0x6f,0x72
			,0x6d,0x61,0x74,0x73,0x54,0x6e,0x61,0x6d,0x65,0x08,0x52,0x76,0x76,0x13,0x00,0x00
			,0x00,0x1e,0x5a,0x7f,0xff,0xf7,0x5f,0x10,0x12,0x69,0x6e,0x70,0x75,0x74,0x4c,0x61
			,0x74,0x65,0x6e,0x63,0x79,0x4d,0x69,0x63,0x72,0x6f,0x73,0x5b,0x73,0x74,0x61,0x74
			,0x75,0x73,0x46,0x6c,0x61,0x67,0x73,0x57,0x41,0x70,0x70,0x6c,0x65,0x54,0x56,0xd4
			,0x1e,0x20,0x22,0x16,0x1f,0x21,0x21,0x17,0x57,0x64,0x65,0x66,0x61,0x75,0x6c,0x74
			,0x5f,0x10,0x24,0x32,0x65,0x33,0x38,0x38,0x30,0x30,0x36,0x2d,0x31,0x33,0x62,0x61
			,0x2d,0x34,0x30,0x34,0x31,0x2d,0x39,0x61,0x36,0x37,0x2d,0x32,0x35,0x64,0x64,0x34
			,0x61,0x34,0x33,0x64,0x35,0x33,0x36,0xd3,0x14,0x16,0x18,0x15,0x1a,0x15,0x5f,0x10
			,0x13,0x6f,0x75,0x74,0x70,0x75,0x74,0x4c,0x61,0x74,0x65,0x6e,0x63,0x79,0x4d,0x69
			,0x63,0x72,0x6f,0x73,0x5e,0x61,0x75,0x64,0x69,0x6f,0x4c,0x61,0x74,0x65,0x6e,0x63
			,0x69,0x65,0x73,0x58,0x72,0x6f,0x74,0x61,0x74,0x69,0x6f,0x6e,0x10,0x01,0x5c,0x68
			,0x65,0x69,0x67,0x68,0x74,0x50,0x69,0x78,0x65,0x6c,0x73,0x56,0x6d,0x61,0x78,0x46
			,0x50,0x53,0x58,0x64,0x65,0x76,0x69,0x63,0x65,0x49,0x44,0x5f,0x10,0x12,0x61,0x75
			,0x64,0x69,0x6f,0x4f,0x75,0x74,0x70,0x75,0x74,0x46,0x6f,0x72,0x6d,0x61,0x74,0x73
			,0x5f,0x10,0x24,0x65,0x30,0x66,0x66,0x38,0x61,0x32,0x37,0x2d,0x36,0x37,0x33,0x38
			,0x2d,0x33,0x64,0x35,0x36,0x2d,0x38,0x61,0x31,0x36,0x2d,0x63,0x63,0x35,0x33,0x61
			,0x61,0x63,0x65,0x65,0x39,0x32,0x35,0x5f,0x10,0x18,0x6b,0x65,0x65,0x70,0x41,0x6c
			,0x69,0x76,0x65,0x53,0x65,0x6e,0x64,0x53,0x74,0x61,0x74,0x73,0x41,0x73,0x42,0x6f
			,0x64,0x79,0x5e,0x68,0x65,0x69,0x67,0x68,0x74,0x50,0x68,0x79,0x73,0x69,0x63,0x61
			,0x6c,0x10,0x65,0x55,0x77,0x69,0x64,0x74,0x68,0x52,0x70,0x69,0x52,0x70,0x6b,0xa2
			,0x1d,0x23,0x11,0x04,0x38,0x11,0x07,0x80,0x00,0x19,0x00,0xb1,0x00,0xfa,0x01,0x8b
			,0x01,0x52,0x01,0x43,0x00,0x7f,0x02,0x22,0x01,0x64,0x01,0x97,0x01,0x6a,0x01,0x4e
			,0x00,0xbf,0x02,0x0c,0x02,0x67,0x02,0x99,0x01,0xb0,0x01,0x57,0x01,0x54,0x01,0x01
			,0x02,0x2b,0x00,0x0a,0x00,0x3a,0x00,0x95,0x00,0x4d,0x01,0xd7,0x02,0x91,0x01,0xf4
			,0x02,0x9f,0x01,0x9f,0x00,0x0f,0x01,0xa8,0x01,0x76,0x01,0x69,0x01,0xde,0x00,0x76
			,0x02,0x9c,0x01,0x20,0x00,0x97,0x00,0xa6,0x00,0x61,0x01,0x6d,0x00,0x3f,0x01,0x50
			,0x00,0xd3,0x00,0x9f,0x02,0xa2,0x02,0x93,0x02,0xa5,0x02,0x03,0x00,0xec,0x02,0x82
			,0x01,0x14,0x02,0x0e,0x00,0x6a,0x00,0x9d,0x00,0x08,0x02,0x1b,0x00,0x93,0x01,0x08
			,0x00,0x48,0x02,0x40,0x00,0x00,0x00,0x00,0x00,0x00,0x02,0x01,0x00,0x00,0x00,0x00
			,0x00,0x00,0x00,0x3e,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00
			,0x00,0x00,0x02,0xa8
	};
	size_t len = sizeof(info);

	/* ★ 模板里的 name 是写死的 "AppleTV"，iOS 连上后就会把设备名显示成 AppleTV。
	   把模板解析成 plist、换成真实设备名（如 "糯米44"）再序列化回去。 */
	plist_t root = NULL;
	plist_from_bin(info, (uint32_t) len, &root);
	if (root) {
		const char *device_name = raop_get_device_name(conn->raop);
		if (!device_name || !device_name[0]) {
			device_name = "Apple TV";
		}
		plist_dict_set_item(root, "name", plist_new_string(device_name));

		char *bin = NULL;
		uint32_t bin_len = 0;
		plist_to_bin(root, &bin, &bin_len);
		plist_free(root);
		if (bin && bin_len > 0) {
			logger_log(conn->raop->logger, LOGGER_INFO,
			           "GET /info → name = %s (%u bytes)", device_name, bin_len);
			*response_data = bin;
			*response_datalen = (int) bin_len;
			http_response_add_header(response, "Content-Type", "application/x-apple-binary-plist");
			return;
		}
		free(bin);
	}

	/* 解析/序列化失败时回退到原始模板 */
	*response_data = malloc(len);
	memcpy(*response_data, info, len);
	if (*response_data) {
        http_response_add_header(response, "Content-Type", "application/x-apple-binary-plist");
		*response_datalen = len;
	}
}

static void
raop_handler_pairsetup(raop_conn_t *conn,
                       http_request_t *request, http_response_t *response,
                       char **response_data, int *response_datalen)
{
	unsigned char public_key[32];
	const char *data;
	int datalen;

	data = http_request_get_data(request, &datalen);
	if (datalen != 32) {
		logger_log(conn->raop->logger, LOGGER_ERR, "Invalid pair-setup data");
		return;
	}

	pairing_get_public_key(conn->raop->pairing, public_key);
    pairing_session_set_setup_status(conn->pairing);

	*response_data = malloc(sizeof(public_key));
	if (*response_data) {
		http_response_add_header(response, "Content-Type", "application/octet-stream");
		memcpy(*response_data, public_key, sizeof(public_key));
		*response_datalen = sizeof(public_key);
	}
}

static void
raop_handler_pairverify(raop_conn_t *conn,
                        http_request_t *request, http_response_t *response,
                        char **response_data, int *response_datalen)
{
    if (pairing_session_check_handshake_status(conn->pairing)) {
        return;
    }
	unsigned char public_key[32];
	unsigned char signature[64];
	const unsigned char *data;
	int datalen;

	data = (unsigned char *) http_request_get_data(request, &datalen);
	if (datalen < 4) {
		logger_log(conn->raop->logger, LOGGER_ERR, "Invalid pair-verify data");
		return;
	}
	switch (data[0]) {
	case 1:
		if (datalen != 4 + 32 + 32) {
			logger_log(conn->raop->logger, LOGGER_ERR, "Invalid pair-verify data");
			return;
		}
		/* We can fall through these errors, the result will just be garbage... */
		if (pairing_session_handshake(conn->pairing, data + 4, data + 4 + 32)) {
			logger_log(conn->raop->logger, LOGGER_ERR, "Error initializing pair-verify handshake");
		}
		/* ★ 把 ecdh_secret 存到 raop 级别：iOS 常常在另一条 TCP 连接上做 SETUP，
		   只放在 per-connection 的 pairing session 里会取到全 0 → 解密全乱 */
		pairing_get_ecdh_secret_key(conn->pairing, conn->raop->ecdh_secret);
		conn->raop->ecdh_secret_valid = 1;
		{
			char ecdhhex[32 * 3 + 1];
			int i;
			for (i = 0; i < 32; i++) sprintf(ecdhhex + i * 3, "%02x ", conn->raop->ecdh_secret[i]);
			ecdhhex[32 * 3] = '\0';
			logger_log(conn->raop->logger, LOGGER_INFO, "pair-verify ecdh = %s", ecdhhex);
		}
		if (pairing_session_get_public_key(conn->pairing, public_key)) {
			logger_log(conn->raop->logger, LOGGER_ERR, "Error getting ECDH public key");
		}
		if (pairing_session_get_signature(conn->pairing, signature)) {
			logger_log(conn->raop->logger, LOGGER_ERR, "Error getting ED25519 signature");
		}
		*response_data = malloc(sizeof(public_key) + sizeof(signature));
		if (*response_data) {
			http_response_add_header(response, "Content-Type", "application/octet-stream");
			memcpy(*response_data, public_key, sizeof(public_key));
			memcpy(*response_data + sizeof(public_key), signature, sizeof(signature));
			*response_datalen = sizeof(public_key) + sizeof(signature);
		}
		break;
	case 0:
		if (datalen != 4 + 64) {
			logger_log(conn->raop->logger, LOGGER_ERR, "Invalid pair-verify data");
			return;
		}

		if (pairing_session_finish(conn->pairing, data + 4)) {
			logger_log(conn->raop->logger, LOGGER_ERR, "Incorrect pair-verify signature");
			http_response_set_disconnect(response, 1);
			return;
		}
        http_response_add_header(response, "Content-Type", "application/octet-stream");
		break;
	}
}

static void
raop_handler_fpsetup(raop_conn_t *conn,
                        http_request_t *request, http_response_t *response,
                        char **response_data, int *response_datalen)
{
	const unsigned char *data;
	int datalen;

	data = (unsigned char *) http_request_get_data(request, &datalen);
	if (datalen == 16) {
		*response_data = malloc(142);
		if (*response_data) {
            http_response_add_header(response, "Content-Type", "application/octet-stream");
			if (!fairplay_setup(conn->fairplay, data, (unsigned char *) *response_data)) {
				*response_datalen = 142;
			} else {
				// Handle error?
				free(*response_data);
				*response_data = NULL;
			}
		}
	} else if (datalen == 164) {
		*response_data = malloc(32);
		if (*response_data) {
            http_response_add_header(response, "Content-Type", "application/octet-stream");
			if (!fairplay_handshake(conn->fairplay, data, (unsigned char *) *response_data)) {
				*response_datalen = 32;
			} else {
				// Handle error?
				free(*response_data);
				*response_data = NULL;
			}
		}
	} else {
		logger_log(conn->raop->logger, LOGGER_ERR, "Invalid fp-setup data length");
		return;
	}
}

/* AirPlay 2: POST /fp-setup2 —— SAPv2.5 FairPlay 握手。
   先只打印请求体结构，确认格式后再实现真正的密钥交换 */
/* AirPlay 2: POST /fp-setup2 —— FairPlay SAPv2.5 握手。
   ★ 对照 air-display/apsdk-public（可用的开源接收器，iOS/YouTube 投屏实测通过）：
     它的处理就是 "200 OK，body 为空"。我们之前回 32 字节 0 反而被 iOS 当成
     "SAPv2.5 已建立"，接着整条连接切成 FairPlay 加密帧（00 00 01 0f ...），
     我们解不开 → 立刻 TEARDOWN，表现就是"连一下就断开"。
     回空 body 等于告诉 iOS "不做 SAPv2.5 加密"，它就会继续用明文 RTSP 往下走。 */
static void
raop_handler_fpsetup2(raop_conn_t *conn,
                      http_request_t *request, http_response_t *response,
                      char **response_data, int *response_datalen)
{
	const unsigned char *data;
	int datalen = 0;
	data = (const unsigned char *) http_request_get_data(request, &datalen);
	logger_log(conn->raop->logger, LOGGER_INFO,
	           "POST /fp-setup2 len = %d → 回 200 空 body（不做 SAPv2.5 加密）", datalen);
	(void) data;
	/* 不返回任何数据：*response_data 保持 NULL、*response_datalen 保持 0 */
}

static void
raop_handler_options(raop_conn_t *conn,
                     http_request_t *request, http_response_t *response,
                     char **response_data, int *response_datalen)
{
	http_response_add_header(response, "Public", "SETUP, RECORD, PAUSE, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER");
}

/* AirPlay Video: GET /server-info —— iOS 通过它判断设备支持哪些能力。
   ★ 严格按 air-display/apsdk-public（iOS / YouTube 投屏实测通过的接收器）的做法：
     返回 **XML plist**，且 features 只给 0x27F（video/photo/videoFairPlay/
     videoVolumeControl/videoHTTPLiveStreams/slideshow/audio），
     故意不带 screen(bit7) 和 SAPv2.5(bit12) —— 这样 iOS 才把我们当"只会走
     /play + HLS 的老式视频接收器"，而不是要求 FairPlay SAPv2.5 加密的 AP2 设备。 */
static void
raop_handler_serverinfo(raop_conn_t *conn,
                        http_request_t *request, http_response_t *response,
                        char **response_data, int *response_datalen)
{
	const char *device_id = raop_get_device_id(conn->raop);
	char *xml;
	int n;
	if (!device_id || !device_id[0]) {
		device_id = "C0:D2:F3:D5:DD:40";
	}

	xml = malloc(1024);
	if (!xml) {
		return;
	}
	n = snprintf(xml, 1024,
	    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
	    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
	    "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
	    "<plist version=\"1.0\">\n"
	    "<dict>\n"
	    "\t<key>features</key>\n"
	    "\t<integer>639</integer>\n"          /* 0x27F */
	    "\t<key>macAddress</key>\n"
	    "\t<string>%s</string>\n"
	    "\t<key>model</key>\n"
	    "\t<string>AppleTV3,1</string>\n"
	    "\t<key>osBuildVersion</key>\n"
	    "\t<string>12B435</string>\n"
	    "\t<key>protovers</key>\n"
	    "\t<string>1.0</string>\n"
	    "\t<key>srcvers</key>\n"
	    "\t<string>220.68</string>\n"
	    "\t<key>vv</key>\n"
	    "\t<integer>2</integer>\n"
	    "\t<key>deviceid</key>\n"
	    "\t<string>%s</string>\n"
	    "</dict>\n"
	    "</plist>", device_id, device_id);

	http_response_add_header(response, "Content-Type", "text/x-apple-plist+xml");
	*response_data = xml;
	*response_datalen = n;
	/* ★ 每收到一次 /server-info 就当作"新投屏会话开始"：先把上一场遗留的事件通道
	   关掉。否则旧连接一直挂着，iOS 认为设备还在会话中，再投时只发到 /server-info
	   就停住（现象就是"投屏退出后再投没反应"）。 */
	httpd_close_event_channel(conn->raop->httpd);
	logger_log(conn->raop->logger, LOGGER_INFO,
	           "GET /server-info → XML, features=0x27F, deviceid=%s (%d bytes)", device_id, n);
}

/* AirPlay Video: POST /reverse —— 事件通道（receiver → sender 的推送），
   必须回 101 Switching Protocols 并把 Connection / Upgrade 原样回显，
   否则 iOS 建不起事件通道，往往就此放弃整次投屏。 */
static void
raop_handler_reverse(raop_conn_t *conn,
                     http_request_t *request, http_response_t *response,
                     char **response_data, int *response_datalen)
{
	const char *purpose   = http_request_get_header(request, "X-Apple-Purpose");
	const char *session   = http_request_get_header(request, "X-Apple-Session-ID");
	const char *connection = http_request_get_header(request, "Connection");
	const char *upgrade   = http_request_get_header(request, "Upgrade");

	logger_log(conn->raop->logger, LOGGER_INFO,
	           "POST /reverse purpose=%s session=%s upgrade=%s",
	           purpose ? purpose : "(none)",
	           session ? session : "(none)",
	           upgrade ? upgrade : "(none)");

	http_response_add_header(response, "Connection", connection ? connection : "Upgrade");
	http_response_add_header(response, "Upgrade", upgrade ? upgrade : "PTTH/1.0");
}

/* 从 "…?key=value" 里取数值，取不到返回 def */
static float
raop_url_get_param(const char *url, const char *key, float def)
{
	const char *p;
	char pattern[32];
	if (!url || !key) {
		return def;
	}
	snprintf(pattern, sizeof(pattern), "%s=", key);
	p = strstr(url, pattern);
	if (!p) {
		return def;
	}
	return (float) atof(p + strlen(pattern));
}

/* AirPlay Video: POST /scrub —— 进度条拖动 */
static void
raop_handler_scrub(raop_conn_t *conn,
                   http_request_t *request, http_response_t *response,
                   char **response_data, int *response_datalen)
{
	const char *url = http_request_get_url(request);
	float pos = raop_url_get_param(url, "position", 0.0f);
	logger_log(conn->raop->logger, LOGGER_INFO, "POST /scrub position = %.4f", pos);
	if (conn->raop->callbacks.control_process) {
		conn->raop->callbacks.control_process(conn->raop->callbacks.cls, 3, pos);
	}
	conn->raop->play_position = pos;
	conn->raop->play_timestamp = time(NULL);
}

/* AirPlay Video: POST /rate —— 1 播放 / 0 暂停 */
static void
raop_handler_rate(raop_conn_t *conn,
                  http_request_t *request, http_response_t *response,
                  char **response_data, int *response_datalen)
{
	const char *url = http_request_get_url(request);
	float rate = raop_url_get_param(url, "value", 1.0f);
	logger_log(conn->raop->logger, LOGGER_INFO, "POST /rate value = %.2f", rate);
	/* ★ 记录暂停时刻：熄屏时 iPhone 会紧跟一个 /stop，用它来区分主动暂停和熄屏 */
	if (rate <= 0.5f) {
		conn->raop->rate0_time = time(NULL);
	}
	if (conn->raop->callbacks.control_process) {
		conn->raop->callbacks.control_process(conn->raop->callbacks.cls, rate > 0.5f ? 1 : 0, rate);
	}
	/* 换倍速前先把位置基准结算到当前，再起新的计时起点 */
	conn->raop->play_position = raop_current_position(conn);
	conn->raop->play_timestamp = time(NULL);
	conn->raop->play_rate = rate;
}

/* AirPlay Video: POST /stop —— 停止播放 */
static void
raop_handler_stop(raop_conn_t *conn,
                  http_request_t *request, http_response_t *response,
                  char **response_data, int *response_datalen)
{
	time_t now = time(NULL);
	/* ★★ 手机熄屏/切后台：iPhone 先发 /rate 0，紧接着（几十毫秒内）发 /stop 把整场会话拆掉。
	   如果照做，电视会立刻退回主界面 —— 但用户期望的是"手机熄屏，电视继续播"。
	   所以 /stop 紧跟 /rate 0 时判定为熄屏，既不停 Java 播放，还把刚才 /rate 0 造成的暂停恢复回来。 */
	if (conn->raop->rate0_time != 0 &&
	    now >= conn->raop->rate0_time &&
	    now - conn->raop->rate0_time <= 2) {
		conn->raop->bg_stop_time = now;
		conn->raop->play_position = raop_current_position(conn);
		conn->raop->play_rate = 1.0;
		conn->raop->play_timestamp = now;
		logger_log(conn->raop->logger, LOGGER_INFO,
		           "POST /stop ignored: 手机熄屏/切后台（紧随 /rate 0），电视继续播放");
		if (conn->raop->callbacks.control_process) {
			conn->raop->callbacks.control_process(conn->raop->callbacks.cls, 1, 1.0f);
		}
		return;
	}
	conn->raop->rate0_time = 0;
	conn->raop->bg_stop_time = 0;
	logger_log(conn->raop->logger, LOGGER_INFO, "POST /stop → 通知 Java 退出播放");
	logger_log(conn->raop->logger, LOGGER_INFO,
	           "POST /stop headers: sessionID=%s contentType=%s",
	           http_request_get_header(request, "X-Apple-Session-ID") ?
	               http_request_get_header(request, "X-Apple-Session-ID") : "(none)",
	           http_request_get_header(request, "Content-Type") ?
	               http_request_get_header(request, "Content-Type") : "(none)");
	if (conn->raop->callbacks.control_process) {
		conn->raop->callbacks.control_process(conn->raop->callbacks.cls, 2, 0.0f);
	}
}

/* AirPlay Video: POST /setProperty —— 一般不需要处理，返回 200 即可 */
static void
raop_handler_set_property(raop_conn_t *conn,
                          http_request_t *request, http_response_t *response,
                          char **response_data, int *response_datalen)
{
	logger_log(conn->raop->logger, LOGGER_DEBUG, "POST /setProperty (ignored)");
}

/* AirPlay Video: GET /getProperty —— 目前不返回任何具体值，返回 200 */
static void
raop_handler_get_property(raop_conn_t *conn,
                          http_request_t *request, http_response_t *response,
                          char **response_data, int *response_datalen)
{
	logger_log(conn->raop->logger, LOGGER_DEBUG, "GET /getProperty (empty 200)");
}

/* AirPlay Video: POST /play —— URL 在 Content-Location header 里 */
static void
raop_handler_play(raop_conn_t *conn,
                  http_request_t *request, http_response_t *response,
                  char **response_data, int *response_datalen)
{
	const char *url = http_request_get_header(request, "Content-Location");
	const char *pos_str = http_request_get_header(request, "Start-Position");
	const char *ctype = http_request_get_header(request, "Content-Type");
	const char *body;
	int bodylen = 0;
	float start_pos = 0.0f;
	char loc_buf[1024];

	body = http_request_get_data(request, &bodylen);
	if (pos_str) {
		start_pos = (float) atof(pos_str);
	}

	/* ★ iOS 的 /play 有两种 body：
	   1) bplist：Content-Location / Start-Position-Seconds（App 内投屏多数是这种）
	   2) 文本："Content-Location: http://..." + "Start-Position: 12.3"
	   只看 header 是拿不到 URL 的，必须把 body 解出来。 */
	loc_buf[0] = '\0';
	if (body && bodylen > 8 &&
	    !strncmp(body, "bplist00", 8)) {
		plist_t root = NULL;
		plist_from_bin(body, (uint32_t) bodylen, &root);
		if (root) {
			plist_t loc = plist_dict_get_item(root, "Content-Location");
			if (loc) {
				char *s = NULL;
				plist_get_string_val(loc, &s);
				if (s) {
					snprintf(loc_buf, sizeof(loc_buf), "%s", s);
					free(s);
				}
			}
			plist_t sp = plist_dict_get_item(root, "Start-Position-Seconds");
			if (sp) {
				double d = 0.0;
				plist_get_real_val(sp, &d);
				start_pos = (float) d;
			}
			plist_free(root);
			url = loc_buf[0] ? loc_buf : url;
			logger_log(conn->raop->logger, LOGGER_INFO,
			           "AirPlay Video /play (bplist) url=%s start=%.3f",
			           url ? url : "(null)", start_pos);
		}
	} else if (body && bodylen > 0) {
		/* 文本 body：逐行找 Content-Location / Start-Position */
		const char *p = body;
		const char *end = body + bodylen;
		while (p < end) {
			const char *eol = memchr(p, '\n', (size_t)(end - p));
			int linelen = eol ? (int)(eol - p) : (int)(end - p);
			if (!strncasecmp(p, "Content-Location:", 17)) {
				const char *v = p + 17;
				int n = linelen - 17;
				while (n > 0 && (*v == ' ' || *v == '\t')) { v++; n--; }
				while (n > 0 && (v[n-1] == '\r' || v[n-1] == ' ')) { n--; }
				if (n > 0 && n < (int) sizeof(loc_buf)) {
					memcpy(loc_buf, v, n);
					loc_buf[n] = '\0';
					url = loc_buf;
				}
			} else if (!strncasecmp(p, "Start-Position:", 15)) {
				start_pos = (float) atof(p + 15);
			}
			p = eol ? eol + 1 : end;
		}
		logger_log(conn->raop->logger, LOGGER_INFO,
		           "AirPlay Video /play (text) url=%s start=%.3f",
		           url ? url : "(null)", start_pos);
	} else {
		logger_log(conn->raop->logger, LOGGER_INFO,
		           "AirPlay Video /play (header only, ctype=%s) url=%s start=%.3f",
		           ctype ? ctype : "(null)", url ? url : "(null)", start_pos);
	}

	if (url && conn->raop->callbacks.play_process) {
		conn->raop->callbacks.play_process(conn->raop->callbacks.cls, url, start_pos);
	}
	/* 记录播放状态，供 GET /playback-info 回报 */
	conn->raop->play_rate = 1.0;
	conn->raop->play_position = start_pos;
	conn->raop->play_timestamp = time(NULL);
	/* ★ 记录本次播放的起点时间：TEARDOWN 用它区分"旧会话迟到的 teardown" */
	conn->raop->play_start_time = conn->raop->play_timestamp;
	/* 新一场播放开始 → 清掉上一场的暂停/熄屏标记 */
	conn->raop->rate0_time = 0;
	conn->raop->bg_stop_time = 0;
	http_response_add_header(response, "Content-Type", "text/plain");
}

/* 当前播放位置（秒）：以最后一次确定的位置 + 经过的时间 × 倍速 估算 */
static double
raop_current_position(raop_conn_t *conn)
{
	double elapsed;
	if (conn->raop->play_rate <= 0.0) {
		return conn->raop->play_position;
	}
	elapsed = difftime(time(NULL), conn->raop->play_timestamp);
	if (elapsed < 0) {
		elapsed = 0;
	}
	return conn->raop->play_position + elapsed * conn->raop->play_rate;
}

/* AirPlay Video: GET /playback-info —— iOS 会一直轮询它。
   之前走 UNHANDLED（200 但没有 body），sender 解析失败 → /rate 0 + /stop，
   表现就是"投了几秒就退出"。这里按参考实现回一份完整的播放状态 plist。 */
static void
raop_handler_playbackinfo(raop_conn_t *conn,
                          http_request_t *request, http_response_t *response,
                          char **response_data, int *response_datalen)
{
	double pos = raop_current_position(conn);
	double rate = conn->raop->play_rate;
	char *xml = malloc(1024);
	if (!xml) {
		return;
	}
	/* duration = 0：投屏的 HLS 多是直播/未知时长，sender 不会因此判失败 */
	*response_datalen = snprintf(xml, 1024,
	    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
	    "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
	    "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
	    "<plist version=\"1.0\">\n"
	    "<dict>\n"
	    "\t<key>duration</key>\n"
	    "\t<real>0.0</real>\n"
	    "\t<key>position</key>\n"
	    "\t<real>%.3f</real>\n"
	    "\t<key>rate</key>\n"
	    "\t<real>%.1f</real>\n"
	    "\t<key>readyToPlay</key>\n"
	    "\t<integer>1</integer>\n"
	    "\t<key>playbackBufferEmpty</key>\n"
	    "\t<integer>0</integer>\n"
	    "\t<key>playbackBufferFull</key>\n"
	    "\t<integer>0</integer>\n"
	    "\t<key>playbackLikelyToKeepUp</key>\n"
	    "\t<integer>1</integer>\n"
	    "\t<key>loadedTimeRanges</key>\n"
	    "\t<array><dict><key>start</key><real>0.0</real>"
	    "<key>duration</key><real>0.0</real></dict></array>\n"
	    "\t<key>seekableTimeRanges</key>\n"
	    "\t<array><dict><key>start</key><real>0.0</real>"
	    "<key>duration</key><real>0.0</real></dict></array>\n"
	    "</dict>\n"
	    "</plist>", pos, rate);
	*response_data = xml;
	http_response_add_header(response, "Content-Type", "text/x-apple-plist+xml");
	logger_log(conn->raop->logger, LOGGER_DEBUG,
	           "GET /playback-info position=%.3f rate=%.1f", pos, rate);
}

/* AirPlay Video: POST /action —— sender 用来下发 unhandledURLResponse 等动作，
   回 200 即可让流程继续 */
static void
raop_handler_action(raop_conn_t *conn,
                    http_request_t *request, http_response_t *response,
                    char **response_data, int *response_datalen)
{
	const char *body;
	int bodylen = 0;
	body = http_request_get_data(request, &bodylen);
	logger_log(conn->raop->logger, LOGGER_INFO, "POST /action len=%d", bodylen);
	/* ★ 把 /action 的 body 打出来：iPhone 熄屏/切后台时会连着发
	   /rate 0 + /action + /stop，这个 body 里带着发送端停播的原因，
	   是区分"用户主动停止"和"手机熄屏"的唯一线索 */
	if (body && bodylen > 0) {
		int dump = bodylen > 160 ? 160 : bodylen;
		char hexbuf[160 * 3 + 1];
		int bi;
		for (bi = 0; bi < dump; bi++) {
			sprintf(hexbuf + bi * 3, "%02x ", (unsigned char) body[bi]);
		}
		hexbuf[dump * 3] = '\0';
		logger_log(conn->raop->logger, LOGGER_INFO, "POST /action body hex = %s", hexbuf);
	}
}

/* AirPlay Video/音频: POST /audioMode —— iOS 建音频会话时会反复发，回 200 即可 */
static void
raop_handler_audio_mode(raop_conn_t *conn,
                        http_request_t *request, http_response_t *response,
                        char **response_data, int *response_datalen)
{
	logger_log(conn->raop->logger, LOGGER_DEBUG, "POST /audioMode → 200");
}

static void
raop_handler_setup(raop_conn_t *conn,
                   http_request_t *request, http_response_t *response,
                   char **response_data, int *response_datalen)
{
    unsigned short remote_cport=0;

    const char *transport;
    int use_udp;
    const char *dacp_id;
    const char *active_remote_header;

    const char *data;
    int datalen;

    data = http_request_get_data(request, &datalen);

    dacp_id = http_request_get_header(request, "DACP-ID");
    active_remote_header = http_request_get_header(request, "Active-Remote");

    if (dacp_id && active_remote_header) {
        logger_log(conn->raop->logger, LOGGER_DEBUG, "DACP-ID: %s", dacp_id);
        logger_log(conn->raop->logger, LOGGER_DEBUG, "Active-Remote: %s", active_remote_header);
        if (conn->raop_rtp) {
            raop_rtp_remote_control_id(conn->raop_rtp, dacp_id, active_remote_header);
        }
    }

    transport = http_request_get_header(request, "Transport");
    if (transport) {
        logger_log(conn->raop->logger, LOGGER_INFO, "Transport: %s", transport);
        use_udp = strncmp(transport, "RTP/AVP/TCP", 11);
    } else {
        logger_log(conn->raop->logger, LOGGER_INFO, "Transport: null");
        use_udp = 0;
    }

    /* 解析bplist */
    plist_t root_node = NULL;
    plist_from_bin(data, datalen, &root_node);
    {
        /* ★ 诊断：把 SETUP 请求完整打出来，确认 et/audioFormat/sr/spf/ch 等字段 */
        char *xml = NULL;
        uint32_t xml_len = 0;
        if (root_node) {
            plist_to_xml(root_node, &xml, &xml_len);
            if (xml) {
                logger_log(conn->raop->logger, LOGGER_INFO, "SETUP plist: %s", xml);
                free(xml);
            }
        }
    }
    plist_t streams_note = plist_dict_get_item(root_node, "streams");
    /* 返回值 */
    plist_t r_node = plist_new_dict();

    if (!PLIST_IS_ARRAY(streams_note)) {
        /* 设置密钥等信息 */
        unsigned char aesiv[16];
        unsigned char aeskey[16];
        logger_log(conn->raop->logger, LOGGER_DEBUG, "SETUP 1");
        /* 第一次setup */
        plist_t eiv_note = plist_dict_get_item(root_node, "eiv");
        char* eiv= NULL;
        uint64_t eiv_len = 0;
        plist_get_data_val(eiv_note, &eiv, &eiv_len);
        memcpy(aesiv, eiv, 16);
        logger_log(conn->raop->logger, LOGGER_DEBUG, "eiv_len = %llu", eiv_len);
        {
            char ivhex[16 * 3 + 1];
            int i;
            for (i = 0; i < 16; i++) sprintf(ivhex + i * 3, "%02x ", aesiv[i]);
            ivhex[16 * 3] = '\0';
            logger_log(conn->raop->logger, LOGGER_INFO, "SETUP eiv = %s", ivhex);
        }
        plist_t ekey_note = plist_dict_get_item(root_node, "ekey");
        char* ekey= NULL;
        uint64_t ekey_len = 0;
        plist_get_data_val(ekey_note, &ekey, &ekey_len);
        logger_log(conn->raop->logger, LOGGER_DEBUG, "ekey_len = %llu", ekey_len);
        /* 时间port */
        uint64_t timing_rport;
        plist_t time_note = plist_dict_get_item(root_node, "timingPort");
        plist_get_uint_val(time_note, &timing_rport);
        logger_log(conn->raop->logger, LOGGER_DEBUG, "timing_rport = %llu", timing_rport);
        /* ekey是72字节，aeskey是16字节 */
        int ret = fairplay_decrypt(conn->fairplay, ekey, aeskey);
        logger_log(conn->raop->logger, LOGGER_DEBUG, "fairplay_decrypt ret = %d", ret);
        unsigned char ecdh_secret[32];
        pairing_get_ecdh_secret_key(conn->pairing, ecdh_secret);
        {
            int i, ecdh_zero = 1;
            for (i = 0; i < 32; i++) if (ecdh_secret[i]) ecdh_zero = 0;
            if (ecdh_zero && conn->raop->ecdh_secret_valid) {
                /* 本连接没做过 pair-verify，用 raop 级别保存的那份 */
                memcpy(ecdh_secret, conn->raop->ecdh_secret, 32);
                logger_log(conn->raop->logger, LOGGER_INFO, "SETUP: use shared ecdh_secret from pair-verify connection");
            }
        }
        {
            /* ★ 确认密钥材料：mirror 视频/音频都是 sha512(aeskey||ecdh_secret) 派生，
               ecdh 全 0 就说明 pair-verify 没完成，解出来必然是乱码 */
            char keyhex[16 * 3 + 1], ecdhhex[32 * 3 + 1];
            int i, ecdh_zero = 1;
            for (i = 0; i < 16; i++) sprintf(keyhex + i * 3, "%02x ", aeskey[i]);
            keyhex[16 * 3] = '\0';
            for (i = 0; i < 32; i++) {
                sprintf(ecdhhex + i * 3, "%02x ", ecdh_secret[i]);
                if (ecdh_secret[i]) ecdh_zero = 0;
            }
            ecdhhex[32 * 3] = '\0';
            logger_log(conn->raop->logger, LOGGER_INFO,
                       "SETUP key: ekey_len = %llu fairplay_ret = %d aeskey = %s", ekey_len, ret, keyhex);
            logger_log(conn->raop->logger, LOGGER_INFO,
                       "SETUP ecdh_secret(zero=%d) = %s", ecdh_zero, ecdhhex);
        }
        conn->raop_rtp_mirror = raop_rtp_mirror_init(conn->raop->logger, &conn->raop->callbacks, conn->remote, conn->remotelen, aeskey, ecdh_secret, timing_rport);
        conn->raop_rtp = raop_rtp_init(conn->raop->logger, &conn->raop->callbacks, conn->remote, conn->remotelen, aeskey, aesiv, ecdh_secret, timing_rport);
    } else {
        int count = plist_array_get_size(streams_note);
        for (int i = 0; i < count; i++) {
            plist_t stream_note = plist_array_get_item(streams_note, 0);
            plist_t type_note = plist_dict_get_item(stream_note, "type");
            uint64_t type;
            plist_get_uint_val(type_note, &type);
            logger_log(conn->raop->logger, LOGGER_DEBUG, "type = %llu", type);
            switch (type) {
                case 110: {
                    /* 镜像数据 */
                    unsigned short tport=0, dport=0;
                    plist_t stream_id_note = plist_dict_get_item(stream_note, "streamConnectionID");
                    uint64_t streamConnectionID;
                    plist_get_uint_val(stream_id_note, &streamConnectionID);
                    logger_log(conn->raop->logger, LOGGER_DEBUG, "streamConnectionID = %llu", streamConnectionID);
                    if (conn->raop_rtp_mirror) {
                        raop_rtp_init_mirror_aes(conn->raop_rtp_mirror, streamConnectionID);
                        raop_rtp_start_mirror(conn->raop_rtp_mirror, use_udp, &tport, &dport);
                        logger_log(conn->raop->logger, LOGGER_DEBUG, "RAOP initialized success");
                    } else {
                        logger_log(conn->raop->logger, LOGGER_ERR, "RAOP not initialized at SETUP, playing will fail!");
                        http_response_set_disconnect(response, 1);
                    }

                    plist_t s_node = plist_new_array();
                    plist_t s_sub_node = plist_new_dict();
                    plist_t data_port_node = plist_new_uint(dport);
                    plist_t type_node = plist_new_uint(110);
                    plist_t event_port_node = plist_new_uint(conn->raop->port);
                    plist_t timing_port_node = plist_new_uint(tport);
                    plist_dict_set_item(s_sub_node, "dataPort", data_port_node);
                    plist_dict_set_item(s_sub_node, "type", type_node);
                    plist_array_append_item(s_node, s_sub_node);
                    plist_dict_set_item(r_node, "eventPort", event_port_node);
                    plist_dict_set_item(r_node, "timingPort", timing_port_node);
                    plist_dict_set_item(r_node, "streams", s_node);
                    uint32_t len = 0;
                    plist_to_bin(r_node, response_data, &len);
                    logger_log(conn->raop->logger, LOGGER_DEBUG, "SETUP 2 len = %d", len);
                    http_response_add_header(response, "Content-Type", "application/x-apple-binary-plist");
                    *response_datalen = len;
                    logger_log(conn->raop->logger, LOGGER_INFO, "dport = %d, tport = %d", dport, tport);
                    break;
                }
                case 96: {
                    /* 音频数据 */
                    unsigned short cport = 0, tport = 0, dport = 0;
                    /* ★ 编码参数决定用哪个解码器：iPhone 新版投屏是 spf=352/ct=2 的 ALAC，
                       老式才是 spf=480 的 AAC-ELD。传错就永远解不出来 → 电视没声音 */
                    uint64_t ct = 0, spf = 0, sr = 0, ch = 0;
                    plist_t attr;
                    attr = plist_dict_get_item(stream_note, "ct");
                    if (attr) plist_get_uint_val(attr, &ct);
                    attr = plist_dict_get_item(stream_note, "spf");
                    if (attr) plist_get_uint_val(attr, &spf);
                    attr = plist_dict_get_item(stream_note, "sr");
                    if (attr) plist_get_uint_val(attr, &sr);
                    attr = plist_dict_get_item(stream_note, "ch");
                    if (attr) plist_get_uint_val(attr, &ch);
                    logger_log(conn->raop->logger, LOGGER_INFO,
                               "SETUP audio stream: ct=%llu spf=%llu sr=%llu ch=%llu",
                               (unsigned long long) ct, (unsigned long long) spf,
                               (unsigned long long) sr, (unsigned long long) ch);
                    if (conn->raop_rtp) {
                        raop_rtp_set_audio_format(conn->raop_rtp, (int) ct, (int) spf, (int) sr, (int) ch);
                        raop_rtp_start_audio(conn->raop_rtp, use_udp, remote_cport, &cport, &tport, &dport);
                        logger_log(conn->raop->logger, LOGGER_DEBUG, "RAOP initialized success");
                    } else {
                        logger_log(conn->raop->logger, LOGGER_ERR, "RAOP not initialized at SETUP, playing will fail!");
                        http_response_set_disconnect(response, 1);
                    }
                    /* 需要返回端口 */
                    /**
                     * <dict>
                <key>streams</key>
                <array>
                    <dict>
                        <key>dataPort</key>
                        <integer>42820</integer>
                        <key>controlPort</key>
                        <integer>46440</integer>
                        <key>type</key>
                        <integer>96</integer>
                    </dict>
                </array>

                <key>timingPort</key>
                <integer>46440</integer>
            </dict>
            </plist>
                     */
                    plist_t s_node = plist_new_array();
                    plist_t s_sub_node = plist_new_dict();
                    plist_t data_port_node = plist_new_uint(dport);
                    plist_t type_node = plist_new_uint(96);
                    plist_t control_port_node = plist_new_uint(cport);
                    /* use mirror ntp */
                    //plist_t timing_port_node = plist_new_uint(tport);
                    plist_dict_set_item(s_sub_node, "dataPort", data_port_node);
                    plist_dict_set_item(s_sub_node, "type", type_node);
                    plist_dict_set_item(s_sub_node, "controlPort", control_port_node);
                    plist_array_append_item(s_node, s_sub_node);
                    //plist_dict_set_item(r_node, "timingPort", timing_port_node);
                    plist_dict_set_item(r_node, "streams", s_node);
                    uint32_t len = 0;
                    plist_to_bin(r_node, response_data, &len);
                    logger_log(conn->raop->logger, LOGGER_DEBUG, "SETUP 3 len = %d", len);
                    http_response_add_header(response, "Content-Type", "application/x-apple-binary-plist");
                    *response_datalen = len;
                    logger_log(conn->raop->logger, LOGGER_INFO, "dport = %d, tport = %d, cport = %d", dport, tport, cport);
                    break;
                }
                default: {
                    logger_log(conn->raop->logger, LOGGER_ERR, "SETUP tries to setup stream of unknown type %d", type);
                    http_response_set_disconnect(response, 1);
                }
            }
        }
    }

}

static void
raop_handler_get_parameter(raop_conn_t *conn,
                           http_request_t *request, http_response_t *response,
                           char **response_data, int *response_datalen)
{
	const char *content_type;
	const char *data;
	int datalen;

	content_type = http_request_get_header(request, "Content-Type");
	data = http_request_get_data(request, &datalen);
	if (!strcmp(content_type, "text/parameters")) {
		const char *current = data;

		while (current) {
			const char *next;
			int handled = 0;

			/* This is a bit ugly, but seems to be how airport works too */
			if (!strncmp(current, "volume\r\n", 8)) {
				const char volume[] = "volume: 0.0\r\n";

				http_response_add_header(response, "Content-Type", "text/parameters");
				*response_data = strdup(volume);
				if (*response_data) {
					*response_datalen = strlen(*response_data);
				}
				handled = 1;
			}

			next = strstr(current, "\r\n");
			if (next && !handled) {
				logger_log(conn->raop->logger, LOGGER_WARNING,
				           "Found an unknown parameter: %.*s", (next - current), current);
				current = next + 2;
			} else if (next) {
				current = next + 2;
			} else {
				current = NULL;
			}
		}
	}
}

static void
raop_handler_set_parameter(raop_conn_t *conn,
                           http_request_t *request, http_response_t *response,
                           char **response_data, int *response_datalen)
{
	const char *content_type;
	const char *data;
	int datalen;

	content_type = http_request_get_header(request, "Content-Type");
	data = http_request_get_data(request, &datalen);
	if (!strcmp(content_type, "text/parameters")) {
		char *datastr;
		datastr = calloc(1, datalen+1);
		if (data && datastr && conn->raop_rtp) {
			memcpy(datastr, data, datalen);
			if (!strncmp(datastr, "volume: ", 8)) {
				float vol = 0.0;
				sscanf(datastr+8, "%f", &vol);
				raop_rtp_set_volume(conn->raop_rtp, vol);
			} else if (!strncmp(datastr, "progress: ", 10)) {
				unsigned int start, curr, end;
				sscanf(datastr+10, "%u/%u/%u", &start, &curr, &end);
				raop_rtp_set_progress(conn->raop_rtp, start, curr, end);
			}
		} else if (!conn->raop_rtp) {
			logger_log(conn->raop->logger, LOGGER_WARNING, "RAOP not initialized at SET_PARAMETER");
		}
		free(datastr);
	} else if (!strcmp(content_type, "image/jpeg") || !strcmp(content_type, "image/png")) {
		logger_log(conn->raop->logger, LOGGER_INFO, "Got image data of %d bytes", datalen);
		if (conn->raop_rtp) {
			raop_rtp_set_coverart(conn->raop_rtp, data, datalen);
		} else {
			logger_log(conn->raop->logger, LOGGER_WARNING, "RAOP not initialized at SET_PARAMETER coverart");
		}
	} else if (!strcmp(content_type, "application/x-dmap-tagged")) {
		logger_log(conn->raop->logger, LOGGER_INFO, "Got metadata of %d bytes", datalen);
		if (conn->raop_rtp) {
			raop_rtp_set_metadata(conn->raop_rtp, data, datalen);
		} else {
			logger_log(conn->raop->logger, LOGGER_WARNING, "RAOP not initialized at SET_PARAMETER metadata");
		}
	}
}


static void
raop_handler_feedback(raop_conn_t *conn,
                           http_request_t *request, http_response_t *response,
                           char **response_data, int *response_datalen)
{
    logger_log(conn->raop->logger, LOGGER_DEBUG, "raop_handler_feedback");
}

static void
raop_handler_record(raop_conn_t *conn,
                      http_request_t *request, http_response_t *response,
                      char **response_data, int *response_datalen)
{
    logger_log(conn->raop->logger, LOGGER_DEBUG, "raop_handler_record");
    http_response_add_header(response, "Audio-Latency", "11025");
    http_response_add_header(response, "Audio-Jack-Status", "connected; type=analog");
}

static void
raop_handler_teardown(raop_conn_t *conn,
				   http_request_t *request, http_response_t *response,
				   char **response_data, int *response_datalen)
{
	const char *data;
	int datalen;
	data = http_request_get_data(request, &datalen);
	/* 解析bplist */
	plist_t root_node = NULL;
	plist_from_bin(data, datalen, &root_node);
	plist_t streams_note = plist_dict_get_item(root_node, "streams");
	if (PLIST_IS_ARRAY(streams_note)) {
		int count = plist_array_get_size(streams_note);
		for (int i = 0; i < count; i++) {
			plist_t stream_note = plist_array_get_item(streams_note, 0);
			plist_t type_note = plist_dict_get_item(stream_note, "type");
			uint64_t type;
			plist_get_uint_val(type_note, &type);
			logger_log(conn->raop->logger, LOGGER_DEBUG, "type = %llu", type);
			switch (type) {
				case 110: {
					/* 销毁镜像数据 */
					if (conn->raop_rtp_mirror) {
						/* Destroy our mirror session */
						raop_rtp_mirror_destroy(conn->raop_rtp_mirror);
						conn->raop_rtp_mirror = NULL;
					}
                    /* 销毁音频数据 */
                    if (conn->raop_rtp) {
                        raop_rtp_destroy(conn->raop_rtp);
                        conn->raop_rtp = NULL;
                    }
					break;
				}
				case 96: {
					/* 停止音频数据 */
					if (conn->raop_rtp) {
                        raop_rtp_stop(conn->raop_rtp);
					}
					break;
				}
				default: {
					logger_log(conn->raop->logger, LOGGER_ERR, "SETUP tries to teardown stream of unknown type %d", type);
					http_response_set_disconnect(response, 1);
				}
			}
		}
	}
	/* ★ B站等 App 点「停止投屏」时只发 TEARDOWN，不会发 POST /stop。之前这里只停了
	   native 的 RTP 会话，Java 侧的 GPlayer 完全不知道 → 电视继续播上一场。
	   统一在 TEARDOWN 里通知 Java 退出播放，新一场投屏才能接管画面。 */
	{
		/* ★★ 切换播放设备再切回来时，iOS 已经用新会话发了 /play（GPlayer 刚起来），
		   旧会话的 TEARDOWN 才姗姗来迟 —— 直接把刚起来的播放停掉，现象就是
		   "切回来电视没反应，停在主界面"。所以 /play 之后 3 秒内的 TEARDOWN 判定为旧会话，忽略。
		   ★★★ 被忽略时连播放状态(play_rate/play_position)也不能清 —— 否则后续
		   /playback-info 会一直回 rate=0 / position=0，sender 以为没在播：APP 显示"未在播放"，
		   切设备 / 退出重进都无反应；但电视其实还在播（因为 GPlayer 没被停），
		   这正是"电视在播、APP 显示未在播放"的根因。 */
		time_t now = time(NULL);
		/* ★ 刚发生过"熄屏导致的 /stop"，紧接着的 TEARDOWN 也是同一场拆除 —— 一并忽略，
		   否则电视又会被叫停 */
		int bg_stop = (conn->raop->bg_stop_time != 0 &&
		               now >= conn->raop->bg_stop_time &&
		               now - conn->raop->bg_stop_time <= 10);
		if (bg_stop) {
			logger_log(conn->raop->logger, LOGGER_INFO,
			           "TEARDOWN ignored: 属于手机熄屏的会话拆除，电视继续播放");
			return;
		}
		int ignore = (conn->raop->play_start_time != 0 &&
		              now >= conn->raop->play_start_time &&
		              now - conn->raop->play_start_time <= 3);
		if (ignore) {
			logger_log(conn->raop->logger, LOGGER_INFO,
			           "TEARDOWN ignored: 新 /play 才开始 %ld 秒，属于旧会话，保留播放状态",
			           (long) (now - conn->raop->play_start_time));
		} else {
			/* 真正的会话结束：清空播放状态，否则下一场 /playback-info 会带上一场的
			   position/rate，sender 会认为接收端状态不对而不肯继续 */
			conn->raop->play_rate = 0.0;
			conn->raop->play_position = 0.0;
			conn->raop->play_timestamp = now;
			conn->raop->play_start_time = 0;
			logger_log(conn->raop->logger, LOGGER_INFO, "TEARDOWN → 通知 Java 停止播放");
			if (conn->raop->callbacks.control_process) {
				conn->raop->callbacks.control_process(conn->raop->callbacks.cls, 2, 0.0f);
			}
		}
	}
}