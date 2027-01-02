/*
 * JNI bridge between org.opencast.media.airplay.Native and the UxPlay RAOP library.
 * Video goes to Java as H.264 access units; audio is decoded here with FFmpeg and
 * goes to Java as 16-bit stereo PCM, so it does not depend on the device's codecs.
 *
 * Part of OpenCast AirPlay, GPL-3.0 (see LICENSE). The dnssd shim is from
 * jqssun/android-airplay-server.
 */
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <android/log.h>

#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/mem.h>

#include "raop.h"
#include "dnssd.h"
#include "logger.h"
#include "android_dnssd_shim.h"

#define TAG "OpenCast.AirPlay"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define CT_ALAC 2
#define CT_AAC_LC 4
#define CT_AAC_ELD 8
#define RATE 44100

/* "pi" announced over mDNS and in /info (AIRPLAY_PI is redirected here by prepare.sh).
   Must differ per device: HappyCast and other UxPlay receivers all share one value. */
char opencast_airplay_pi[40] = "2e388006-13ba-4041-9a67-25dd4a43d536";

static JavaVM *g_vm;
static pthread_key_t g_detach;

typedef struct {
    raop_t *raop;
    dnssd_t *dnssd;
    jobject cb;
    jmethodID on_video, on_audio, on_mirror, on_size, on_volume, on_event;
    /* audio decoder: audio thread only, except under audio_lock at teardown */
    pthread_mutex_t audio_lock;
    AVCodecContext *dec;
    AVPacket *pkt;
    AVFrame *frame;
    int dec_ct, dec_spf;
    volatile int spf;
    int16_t *pcm;
    int pcm_cap;
    unsigned audio_errors;
} server_t;

int raop_is_listening(raop_t *raop);         /* added by uxplay-robust.patch */

enum { EV_CONNECT = 1, EV_DISCONNECT, EV_FEEDBACK, EV_RESET, EV_AUDIO_STOP, EV_AUDIO_FLUSH, EV_BAD_VIDEO, EV_SENDER };

/* Android aborts the process when a thread that was attached exits without detaching. */
static void detach_thread(void *v) { (void) v; (*g_vm)->DetachCurrentThread(g_vm); }

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_vm = vm;
    pthread_key_create(&g_detach, detach_thread);
    return JNI_VERSION_1_6;
}

static JNIEnv *env_get(void) {
    JNIEnv *env = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6) == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
        pthread_setspecific(g_detach, (void *) 1);
    }
    return env;
}

static void env_check(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

static void event(server_t *s, int what, int arg) {
    JNIEnv *env = env_get();
    if (!env) return;
    (*env)->CallVoidMethod(env, s->cb, s->on_event, (jint) what, (jint) arg);
    env_check(env);
}

/* ------------------------------------------------------------------ audio */

static void audio_close(server_t *s) {
    av_frame_free(&s->frame);
    av_packet_free(&s->pkt);
    avcodec_free_context(&s->dec);
    s->dec_ct = 0;
}

static bool audio_open(server_t *s, int ct, int spf) {
    uint8_t csd[36] = {0};
    int len;
    enum AVCodecID id = AV_CODEC_ID_AAC;
    if (ct == CT_AAC_ELD) {
        /* AudioSpecificConfig: AOT 39, 44100 Hz, stereo, then ELDSpecificConfig */
        csd[0] = 0xF8; csd[1] = 0xE8; csd[2] = spf == 512 ? 0x40 : 0x50; csd[3] = 0;
        len = 4;
    } else if (ct == CT_AAC_LC) {
        csd[0] = 0x12; csd[1] = 0x10;
        len = 2;
    } else if (ct == CT_ALAC) {
        /* 'alac' atom with an ALACSpecificConfig */
        static const uint8_t head[12] = {0, 0, 0, 36, 'a', 'l', 'a', 'c', 0, 0, 0, 0};
        uint8_t *c = csd + 12;
        memcpy(csd, head, 12);
        c[2] = spf >> 8; c[3] = spf & 0xff;
        c[5] = 16; c[6] = 40; c[7] = 10; c[8] = 14; c[9] = 2; c[11] = 0xff;
        c[22] = RATE >> 8; c[23] = RATE & 0xff;
        len = 36;
        id = AV_CODEC_ID_ALAC;
    } else {
        LOGE("unknown audio type %d", ct);
        return false;
    }
    const AVCodec *codec = avcodec_find_decoder(id);
    s->dec = codec ? avcodec_alloc_context3(codec) : NULL;
    if (!s->dec) return false;
    s->dec->extradata = av_mallocz(len + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!s->dec->extradata) { audio_close(s); return false; }
    memcpy(s->dec->extradata, csd, len);
    s->dec->extradata_size = len;
    s->dec->sample_rate = RATE;
    av_channel_layout_default(&s->dec->ch_layout, 2);
    s->dec->thread_count = 1;
    s->pkt = av_packet_alloc();
    s->frame = av_frame_alloc();
    if (!s->pkt || !s->frame || avcodec_open2(s->dec, codec, NULL) < 0) {
        LOGE("cannot open the audio decoder for type %d", ct);
        audio_close(s);
        return false;
    }
    LOGI("audio decoder %s, type %d, %d samples per packet", codec->name, ct, spf);
    return true;
}

static int16_t clip16(float v) {
    long x = lrintf(v * 32768.0f);
    return (int16_t) (x > 32767 ? 32767 : x < -32768 ? -32768 : x);
}

static bool audio_to_pcm(server_t *s, int n) {
    if (s->frame->ch_layout.nb_channels != 2) return false;
    if (n > s->pcm_cap) {
        int16_t *p = realloc(s->pcm, (size_t) n * 4);
        if (!p) return false;
        s->pcm = p;
        s->pcm_cap = n;
    }
    if (s->frame->format == AV_SAMPLE_FMT_FLTP) {
        const float *l = (const float *) s->frame->data[0], *r = (const float *) s->frame->data[1];
        for (int i = 0; i < n; i++) { s->pcm[2 * i] = clip16(l[i]); s->pcm[2 * i + 1] = clip16(r[i]); }
    } else if (s->frame->format == AV_SAMPLE_FMT_S16P) {
        const int16_t *l = (const int16_t *) s->frame->data[0], *r = (const int16_t *) s->frame->data[1];
        for (int i = 0; i < n; i++) { s->pcm[2 * i] = l[i]; s->pcm[2 * i + 1] = r[i]; }
    } else {
        return false;
    }
    return true;
}

static void cb_audio(void *cls, raop_ntp_t *ntp, audio_decode_struct *d) {
    (void) ntp;
    server_t *s = cls;
    if (!d->data || d->data_len <= 0) return;
    pthread_mutex_lock(&s->audio_lock);
    int spf = s->spf > 0 ? s->spf : d->ct == CT_ALAC ? 352 : d->ct == CT_AAC_ELD ? 480 : 1024;
    if (!s->dec || s->dec_ct != d->ct || s->dec_spf != spf) {
        audio_close(s);
        if (!audio_open(s, d->ct, spf)) goto out;
        s->dec_ct = d->ct;
        s->dec_spf = spf;
    }
    /* FFmpeg may read past the end; raop_buffer does not pad */
    if (av_new_packet(s->pkt, d->data_len) < 0) goto out;
    memcpy(s->pkt->data, d->data, d->data_len);
    int ret = avcodec_send_packet(s->dec, s->pkt);
    av_packet_unref(s->pkt);
    if (ret < 0) {
        if (s->audio_errors++ % 200 == 0) LOGW("audio packet not decodable (%d, %u so far)", ret, s->audio_errors);
        goto out;
    }
    int64_t pts = (int64_t) d->ntp_time_local;
    while (avcodec_receive_frame(s->dec, s->frame) == 0) {
        int n = s->frame->nb_samples;
        if (n <= 0 || !audio_to_pcm(s, n)) continue;
        JNIEnv *env = env_get();
        if (!env) break;
        jbyteArray arr = (*env)->NewByteArray(env, n * 4);
        if (!arr) { env_check(env); break; }
        (*env)->SetByteArrayRegion(env, arr, 0, n * 4, (const jbyte *) s->pcm);
        (*env)->CallVoidMethod(env, s->cb, s->on_audio, arr, (jlong) pts);
        env_check(env);
        (*env)->DeleteLocalRef(env, arr);
        if (pts) pts += (int64_t) n * 1000000000LL / RATE;
    }
out:
    pthread_mutex_unlock(&s->audio_lock);
}

static void cb_audio_format(void *cls, unsigned char *ct, unsigned short *spf, bool *screen, bool *media, uint64_t *fmt) {
    (void) screen; (void) media;
    LOGI("audio format ct=%d spf=%d format=0x%llx", *ct, *spf, (unsigned long long) *fmt);
    ((server_t *) cls)->spf = *spf;
}

/* ------------------------------------------------------------------ video */

static void cb_video(void *cls, raop_ntp_t *ntp, video_decode_struct *d) {
    (void) ntp;
    server_t *s = cls;
    if (!d->data || d->data_len <= 0) return;
    if (d->data[0]) {                       /* marked by raop_rtp_mirror: decryption failed */
        event(s, EV_BAD_VIDEO, d->data_len);
        return;
    }
    JNIEnv *env = env_get();
    if (!env) return;
    jbyteArray arr = (*env)->NewByteArray(env, d->data_len);
    if (!arr) { env_check(env); return; }
    (*env)->SetByteArrayRegion(env, arr, 0, d->data_len, (const jbyte *) d->data);
    (*env)->CallVoidMethod(env, s->cb, s->on_video, arr, (jlong) d->ntp_time_local);
    env_check(env);
    (*env)->DeleteLocalRef(env, arr);
}

static void cb_size(void *cls, float *ws, float *hs, float *w, float *h) {
    server_t *s = cls;
    JNIEnv *env = env_get();
    if (!env) return;
    (*env)->CallVoidMethod(env, s->cb, s->on_size, (jint) *ws, (jint) *hs, (jint) *w, (jint) *h);
    env_check(env);
}

static void cb_mirror(void *cls, bool running) {
    server_t *s = cls;
    JNIEnv *env = env_get();
    if (!env) return;
    (*env)->CallVoidMethod(env, s->cb, s->on_mirror, (jboolean) running);
    env_check(env);
}

static int cb_codec(void *cls, video_codec_t c) { (void) cls; return c == VIDEO_CODEC_H264 ? 0 : -1; }

/* ---------------------------------------------------------------- session */

static void cb_volume(void *cls, float db) {
    server_t *s = cls;
    JNIEnv *env = env_get();
    if (!env) return;
    (*env)->CallVoidMethod(env, s->cb, s->on_volume, (jfloat) db);
    env_check(env);
}

static double cb_initial_volume(void *cls) { (void) cls; return 0.0; }
static void cb_sender(void *cls, char *id, char *model, char *name, bool *admit) {
    (void) admit;
    LOGI("sender: %s", model ? model : "?");
    event(cls, EV_SENDER, 0);
}
static void cb_conn_init(void *cls) { event(cls, EV_CONNECT, 0); }
static void cb_conn_destroy(void *cls) { event(cls, EV_DISCONNECT, 0); }
static void cb_feedback(void *cls) { event(cls, EV_FEEDBACK, 0); }
static void cb_conn_reset(void *cls, int reason) { event(cls, EV_RESET, reason); }
static void cb_audio_stop(void *cls) { event(cls, EV_AUDIO_STOP, 0); }
static void cb_audio_flush(void *cls) { event(cls, EV_AUDIO_FLUSH, 0); }
static void cb_video_reset(void *cls, reset_type_t t) { (void) cls; LOGI("video reset %d", (int) t); }
static void cb_pause(void *cls) { (void) cls; LOGI("video paused by the sender"); }
static void cb_resume(void *cls) { (void) cls; LOGI("video resumed"); }
static void cb_video_flush(void *cls) { (void) cls; }

static void log_cb(void *cls, int level, const char *msg) {
    (void) cls;
    int p = level <= LOGGER_ERR ? ANDROID_LOG_ERROR : level == LOGGER_WARNING ? ANDROID_LOG_WARN
            : level <= LOGGER_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG;
    __android_log_print(p, TAG, "%s", msg);
}

/* -------------------------------------------------------------------- JNI */

#define J(name) Java_org_opencast_media_airplay_Native_##name

JNIEXPORT void JNICALL J(destroy)(JNIEnv *env, jclass c, jlong h);

JNIEXPORT jlong JNICALL J(create)(JNIEnv *env, jclass c, jobject cb, jbyteArray hw, jstring name,
                                  jstring key_file, jstring pi, jint w, jint h, jint fps) {
    (void) c;
    server_t *s = calloc(1, sizeof(*s));
    if (!s) return 0;
    pthread_mutex_init(&s->audio_lock, NULL);
    jclass k = (*env)->GetObjectClass(env, cb);
    s->cb = (*env)->NewGlobalRef(env, cb);
    s->on_video = (*env)->GetMethodID(env, k, "onVideo", "([BJ)V");
    s->on_audio = (*env)->GetMethodID(env, k, "onAudio", "([BJ)V");
    s->on_mirror = (*env)->GetMethodID(env, k, "onMirror", "(Z)V");
    s->on_size = (*env)->GetMethodID(env, k, "onSize", "(IIII)V");
    s->on_volume = (*env)->GetMethodID(env, k, "onVolume", "(F)V");
    s->on_event = (*env)->GetMethodID(env, k, "onEvent", "(II)V");
    if ((*env)->ExceptionCheck(env)) return 0;

    raop_callbacks_t r;
    memset(&r, 0, sizeof(r));
    r.cls = s;
    r.audio_process = cb_audio;
    r.video_process = cb_video;
    r.video_pause = cb_pause;
    r.video_resume = cb_resume;
    r.conn_feedback = cb_feedback;
    r.conn_reset = cb_conn_reset;
    r.video_reset = cb_video_reset;
    r.report_client_request = cb_sender;
    r.conn_init = cb_conn_init;
    r.conn_destroy = cb_conn_destroy;
    r.audio_flush = cb_audio_flush;
    r.video_flush = cb_video_flush;
    r.audio_set_client_volume = cb_initial_volume;
    r.audio_set_volume = cb_volume;
    r.audio_stop_coverart_rendering = cb_audio_stop;
    r.audio_get_format = cb_audio_format;
    r.video_report_size = cb_size;
    r.mirror_video_running = cb_mirror;
    r.video_set_codec = cb_codec;

    char mac[6];
    (*env)->GetByteArrayRegion(env, hw, 0, 6, (jbyte *) mac);
    char id[18];
    snprintf(id, sizeof(id), "%02X:%02X:%02X:%02X:%02X:%02X", mac[0] & 0xff, mac[1] & 0xff, mac[2] & 0xff,
             mac[3] & 0xff, mac[4] & 0xff, mac[5] & 0xff);
    const char *kf = (*env)->GetStringUTFChars(env, key_file, NULL);
    const char *nm = (*env)->GetStringUTFChars(env, name, NULL);
    const char *p = (*env)->GetStringUTFChars(env, pi, NULL);
    snprintf(opencast_airplay_pi, sizeof(opencast_airplay_pi), "%s", p);
    int err = 0;
    s->raop = raop_init(&r);
    if (s->raop) {
        raop_set_log_callback(s->raop, log_cb, NULL);
        raop_set_log_level(s->raop, LOGGER_INFO);
        /* nohold: a new sender takes over, so a sender that vanished cannot block the screen */
        if (raop_init2(s->raop, 1, id, kf) < 0) { LOGE("raop_init2 failed"); raop_destroy(s->raop); s->raop = NULL; }
    }
    if (s->raop) {
        s->dnssd = dnssd_init(nm, (int) strlen(nm), mac, 6, &err, 0);
        if (s->dnssd) raop_set_dnssd(s->raop, s->dnssd);
        raop_set_plist(s->raop, "width", w);
        raop_set_plist(s->raop, "height", h);
        raop_set_plist(s->raop, "refreshRate", fps);
        raop_set_plist(s->raop, "maxFPS", fps);
        raop_set_plist(s->raop, "overscanned", 0);
    }
    (*env)->ReleaseStringUTFChars(env, key_file, kf);
    (*env)->ReleaseStringUTFChars(env, name, nm);
    (*env)->ReleaseStringUTFChars(env, pi, p);
    if (!s->raop || !s->dnssd) { J(destroy)(env, c, (jlong) (intptr_t) s); return 0; }
    return (jlong) (intptr_t) s;
}

/* Ports 0 = any. udp: timing, control, audio data. Returns the port, or -1. */
JNIEXPORT jint JNICALL J(start)(JNIEnv *env, jclass c, jlong h, jint port, jint base) {
    (void) env; (void) c;
    server_t *s = (server_t *) (intptr_t) h;
    if (base > 0) {
        unsigned short udp[3] = {(unsigned short) base, (unsigned short) (base + 1), (unsigned short) (base + 2)};
        unsigned short tcp[2] = {(unsigned short) (base + 3), (unsigned short) port};
        raop_set_udp_ports(s->raop, udp);
        raop_set_tcp_ports(s->raop, tcp);
    }
    unsigned short p = (unsigned short) port;
    if (raop_start_httpd(s->raop, &p) < 0) return -1;
    raop_set_port(s->raop, p);
    dnssd_register_raop(s->dnssd, p);
    dnssd_register_airplay(s->dnssd, p);
    return p;
}

JNIEXPORT jboolean JNICALL J(listening)(JNIEnv *env, jclass c, jlong h) {
    (void) env; (void) c;
    return raop_is_listening(((server_t *) (intptr_t) h)->raop) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL J(destroy)(JNIEnv *env, jclass c, jlong h) {
    (void) c;
    server_t *s = (server_t *) (intptr_t) h;
    if (!s) return;
    if (s->raop) { raop_stop_httpd(s->raop); raop_destroy(s->raop); }
    if (s->dnssd) dnssd_destroy(s->dnssd);
    pthread_mutex_lock(&s->audio_lock);
    audio_close(s);
    pthread_mutex_unlock(&s->audio_lock);
    pthread_mutex_destroy(&s->audio_lock);
    free(s->pcm);
    (*env)->DeleteGlobalRef(env, s->cb);
    free(s);
}

/* TXT entries as "key=value" */
JNIEXPORT jobjectArray JNICALL J(txt)(JNIEnv *env, jclass c, jlong h, jboolean raop) {
    (void) c;
    server_t *s = (server_t *) (intptr_t) h;
    int n = raop ? android_dnssd_get_raop_txt_count(s->dnssd) : android_dnssd_get_airplay_txt_count(s->dnssd);
    jobjectArray out = (*env)->NewObjectArray(env, n, (*env)->FindClass(env, "java/lang/String"), NULL);
    for (int i = 0; i < n; i++) {
        char b[200];
        snprintf(b, sizeof(b), "%s=%s",
                 raop ? android_dnssd_get_raop_txt_key(s->dnssd, i) : android_dnssd_get_airplay_txt_key(s->dnssd, i),
                 raop ? android_dnssd_get_raop_txt_val(s->dnssd, i) : android_dnssd_get_airplay_txt_val(s->dnssd, i));
        jstring v = (*env)->NewStringUTF(env, b);
        (*env)->SetObjectArrayElement(env, out, i, v);
        (*env)->DeleteLocalRef(env, v);
    }
    return out;
}

JNIEXPORT jstring JNICALL J(raopName)(JNIEnv *env, jclass c, jlong h) {
    (void) c;
    return (*env)->NewStringUTF(env, android_dnssd_get_raop_servname(((server_t *) (intptr_t) h)->dnssd));
}

JNIEXPORT void JNICALL J(unmask)(JNIEnv *env, jclass c, jbyteArray d, jint mask) {
    (void) c;
    jsize n = (*env)->GetArrayLength(env, d);
    uint8_t *p = (*env)->GetPrimitiveArrayCritical(env, d, NULL);
    if (!p) return;
    uint32_t m = (uint32_t) mask;
    jsize i = 0;
    for (; i + 4 <= n; i += 4) {
        uint32_t v;
        memcpy(&v, p + i, 4);
        v ^= m;
        memcpy(p + i, &v, 4);
    }
    for (; i < n; i++) p[i] ^= (uint8_t) (m >> (8 * (i & 3)));
    (*env)->ReleasePrimitiveArrayCritical(env, d, p, 0);
}

JNIEXPORT jint JNICALL J(startCode)(JNIEnv *env, jclass c, jbyteArray d, jint from) {
    (void) c;
    jsize n = (*env)->GetArrayLength(env, d), found = n;
    if (from < 0 || from >= n) return n;
    const uint8_t *p = (*env)->GetPrimitiveArrayCritical(env, d, NULL);
    if (!p) return n;
    for (jsize i = from; i + 3 <= n; ) {
        if (p[i + 2] > 1) i += 3;
        else if (p[i + 2] == 1 && !p[i] && !p[i + 1]) { found = i; break; }
        else i++;
    }
    (*env)->ReleasePrimitiveArrayCritical(env, d, (void *) p, JNI_ABORT);
    return found;
}
