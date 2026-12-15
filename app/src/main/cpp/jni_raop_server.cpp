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

#include <jni.h>
#include <cstddef>
#include "raop.h"
#include "dnssd.h"
#include "log.h"
#include "stream.h"
#include "logger.h"
#include <malloc.h>
#include <cstring>
#include <cmath>
#include <string>
#include "raop_server.h"

static JavaVM* g_JavaVM;

void OnRecvAudioData(void *observer, pcm_data_struct *data) {
    jobject obj = (jobject) observer;
    JNIEnv* jniEnv = NULL;
    g_JavaVM->AttachCurrentThread(&jniEnv, NULL);
    jclass cls = jniEnv->GetObjectClass(obj);
    jmethodID onRecvVideoDataM = jniEnv->GetMethodID(cls, "onRecvAudioData", "([SJ)V");
    jniEnv->DeleteLocalRef(cls);
    jshortArray sarr = jniEnv->NewShortArray(data->data_len);
    if (sarr == NULL) return;
    jniEnv->SetShortArrayRegion(sarr, (jint) 0, data->data_len, (jshort *) data->data);
    jniEnv->CallVoidMethod(obj, onRecvVideoDataM, sarr, (uint64_t) data->pts);
    jniEnv->DeleteLocalRef(sarr);
    g_JavaVM->DetachCurrentThread();
}

void OnRecvVideoData(void *observer, h264_decode_struct *data) {
    jobject obj = (jobject) observer;
    JNIEnv* jniEnv = NULL;
    g_JavaVM->AttachCurrentThread(&jniEnv, NULL);
    jclass cls = jniEnv->GetObjectClass(obj);
    jmethodID onRecvVideoDataM = jniEnv->GetMethodID(cls, "onRecvVideoData", "([BIJJII)V");
    jniEnv->DeleteLocalRef(cls);
    jbyteArray barr = jniEnv->NewByteArray(data->data_len);
    if (barr == NULL) return;
    jniEnv->SetByteArrayRegion(barr, (jint) 0, data->data_len, (jbyte *) data->data);
    jniEnv->CallVoidMethod(obj, onRecvVideoDataM, barr, data->frame_type,
                                         data->pts, data->pts, data->width, data->height);
    free(data->data);
    jniEnv->DeleteLocalRef(barr);
    g_JavaVM->DetachCurrentThread();
}

extern "C" void
audio_process(void *cls, void *opaque, pcm_data_struct *data)
{
    auto *session = (audio_session_t *)opaque;
    for (int i = 0; i < data->data_len; i++) {
        data->data[i] = data->data[i] * session->volume;
    }
    OnRecvAudioData(cls, data);
}

extern "C" void
video_process(void *cls, h264_decode_struct *data)
{
    OnRecvVideoData(cls, data);
}

/* ★ AirPlay Video —— native POST /play 收到 URL 后回调 Java 去拉起播放器 */
void OnAirPlayPlay(void *observer, const char *url, float startPos) {
    jobject obj = (jobject) observer;
    JNIEnv* jniEnv = NULL;
    g_JavaVM->AttachCurrentThread(&jniEnv, NULL);
    jclass cls = jniEnv->GetObjectClass(obj);
    jmethodID m = jniEnv->GetMethodID(cls, "onAirPlayPlay", "(Ljava/lang/String;F)V");
    if (m != NULL && url != NULL) {
        jstring jurl = jniEnv->NewStringUTF(url);
        jniEnv->CallVoidMethod(obj, m, jurl, startPos);
        jniEnv->DeleteLocalRef(jurl);
    }
    jniEnv->DeleteLocalRef(cls);
    g_JavaVM->DetachCurrentThread();
}

extern "C" void
play_process(void *cls, const char *url, float start_pos)
{
    OnAirPlayPlay(cls, url, start_pos);
}

/* ★ AirPlay Video 控制 —— /scrub /rate /stop 回调 Java */
extern "C" void
control_process(void *cls, int action, float value)
{
    if (cls == NULL) return;
    jobject obj = (jobject) cls;
    JNIEnv* jniEnv = NULL;
    g_JavaVM->AttachCurrentThread(&jniEnv, NULL);
    jclass jc = jniEnv->GetObjectClass(obj);
    jmethodID m = jniEnv->GetMethodID(jc, "onAirPlayControl", "(IF)V");
    if (m != NULL) {
        jniEnv->CallVoidMethod(obj, m, (jint) action, (jfloat) value);
    }
    jniEnv->DeleteLocalRef(jc);
    g_JavaVM->DetachCurrentThread();
}

extern "C" JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM* vm, void* reserved) {
    g_JavaVM = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_zxt_dlna_dmp_RaopServer_start(JNIEnv* env, jobject object, jstring deviceName, jbyteArray hwAddr, jint airplayPort) {
    const char *device_name = env->GetStringUTFChars(deviceName, 0);
    jbyte *hw_addr = env->GetByteArrayElements(hwAddr, 0);
    jsize hw_addr_len = env->GetArrayLength(hwAddr);
    void* cls = (void *) env->NewGlobalRef(object);
    raop_server_t* raop_server = raop_server_init(cls, audio_process, video_process, play_process, control_process);
    raop_server_start(raop_server, device_name, (char*) hw_addr, hw_addr_len);
    env->ReleaseByteArrayElements(hwAddr, hw_addr, 0);
    env->ReleaseStringUTFChars(deviceName, device_name);
    return (jlong) (void *) raop_server;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_zxt_dlna_dmp_RaopServer_getPort(JNIEnv* env, jobject object, jlong opaque) {
    auto * raop_server = (raop_server_t *) (void *) opaque;
    return raop_server_get_port(raop_server);
}

extern "C" JNIEXPORT void JNICALL
Java_com_zxt_dlna_dmp_RaopServer_setPlaybackState(JNIEnv* env, jobject object, jlong opaque,
                                                   jdouble position, jdouble duration) {
    if (opaque == 0) return;
    auto *raop_server = (raop_server_t *) (void *) opaque;
    raop_server_set_playback_state(raop_server, position, duration);
}

extern "C" JNIEXPORT void JNICALL
Java_com_zxt_dlna_dmp_RaopServer_stop(JNIEnv* env, jobject object, jlong opaque) {
    if (opaque == 0) return;
    auto * raop_server = (raop_server_t *) (void *) opaque;
    // ★ 先取 cls（native 里是 void*，其实就是 GlobalRef），再 destroy，最后安全删
    // 防止 destroy 后内存被 free 导致 cls 指针失效 → DeleteGlobalRef abort trap
    void *cls = raop_server_get_cls(raop_server);
    raop_server_destroy(raop_server);
    if (cls != nullptr) {
        // 用 IsSameObject 先校验引用有效性，无效就不删了
        if (!env->IsSameObject((jobject)cls, nullptr)) {
            env->DeleteGlobalRef((jobject)cls);
        }
    }
}
