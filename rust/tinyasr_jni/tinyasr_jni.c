#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"

/* Thread-safe persistent model cache (one loaded pack in RAM at a time, ~46 MB). */
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static tinyasr_models *g_models = NULL;
static char g_model_path[1024] = {0};

static void append_str(char **buf, size_t *len, size_t *cap, const char *s, size_t n) {
    if (n == 0) return;
    if (*len + n + 1 > *cap) {
        size_t next = (*cap == 0) ? 256 : *cap;
        while (next < *len + n + 1) next *= 2;
        char *grown = (char *)realloc(*buf, next);
        if (!grown) return;
        *buf = grown;
        *cap = next;
    }
    memcpy(*buf + *len, s, n);
    *len += n;
    (*buf)[*len] = '\0';
}

/* Extracts "text":"..." values from TinyASR's JSON chunk array without external JSON deps. */
static void extract_json_texts(const char *json, char **out, size_t *len, size_t *cap) {
    if (!json) return;
    const char *p = json;
    while ((p = strstr(p, "\"text\":\"")) != NULL) {
        p += 8;
        if (*len > 0) append_str(out, len, cap, " ", 1);
        while (*p && *p != '"') {
            if (*p == '\\' && p[1]) {
                p++;
                char c = *p;
                if (c == 'n') c = ' ';
                else if (c == 't') c = ' ';
                else if (c == 'r') c = ' ';
                append_str(out, len, cap, &c, 1);
                p++;
            } else {
                append_str(out, len, cap, p, 1);
                p++;
            }
        }
        if (*p == '"') p++;
    }
}

static void find_companion_vad(const char *model_path, char *vad_out, size_t vad_cap) {
    vad_out[0] = '\0';
    if (!model_path) return;
    const char *slash = strrchr(model_path, '/');
    if (!slash) return;
    size_t dir_len = (size_t)(slash - model_path);
    if (dir_len + 32 >= vad_cap) return;
    snprintf(vad_out, vad_cap, "%.*s/../silero_vad.onnx", (int)dir_len, model_path);
    FILE *f = fopen(vad_out, "rb");
    if (f) {
        fclose(f);
    } else {
        vad_out[0] = '\0';
    }
}

JNIEXPORT jstring JNICALL
Java_ai_antigem_data_pro_TinyAsrJni_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)clazz;
    char buf[64];
    snprintf(buf, sizeof(buf), "tinyasr-c-api-v%u", (unsigned)tinyasr_version());
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jstring JNICALL
Java_ai_antigem_data_pro_TinyAsrJni_nativeTranscribe(
    JNIEnv *env,
    jclass clazz,
    jstring modelPath,
    jfloatArray pcm16k,
    jint nThreads
) {
    (void)clazz;
    if (!modelPath || !pcm16k) return NULL;
    jsize n = (*env)->GetArrayLength(env, pcm16k);
    if (n <= 0) return NULL;

    const char *path = (*env)->GetStringUTFChars(env, modelPath, NULL);
    if (!path || path[0] == '\0') {
        if (path) (*env)->ReleaseStringUTFChars(env, modelPath, path);
        return NULL;
    }

    jfloat *samples = (*env)->GetFloatArrayElements(env, pcm16k, NULL);
    if (!samples) {
        (*env)->ReleaseStringUTFChars(env, modelPath, path);
        return NULL;
    }

    pthread_mutex_lock(&g_lock);

    if (!g_models || strncmp(g_model_path, path, sizeof(g_model_path) - 1) != 0) {
        if (g_models) {
            tinyasr_free(g_models);
            g_models = NULL;
            g_model_path[0] = '\0';
        }
        char vad_path[1024];
        char err[512] = {0};
        find_companion_vad(path, vad_path, sizeof(vad_path));
        g_models = tinyasr_load_file(path, vad_path[0] ? vad_path : NULL, err, sizeof(err));
        if (g_models) {
            strncpy(g_model_path, path, sizeof(g_model_path) - 1);
            g_model_path[sizeof(g_model_path) - 1] = '\0';
        }
    }

    char *out = NULL;
    size_t out_len = 0, out_cap = 0;

    if (g_models && tinyasr_lang_count(g_models) > 0) {
        uint32_t thr = (nThreads < 1) ? 1u : ((nThreads > 4) ? 4u : (uint32_t)nThreads);
        tinyasr_set_threads(g_models, thr);
        const char *lang = tinyasr_lang(g_models, 0);
        char err[512] = {0};
        tinyasr_file *f = tinyasr_file_new(g_models, lang, 0, err, sizeof(err));
        if (f) {
            tinyasr_file_push(f, (const float *)samples, (size_t)n);
            const char *chunk;
            while ((chunk = tinyasr_file_next(f)) != NULL) {
                extract_json_texts(chunk, &out, &out_len, &out_cap);
            }
            tinyasr_file_finish(f);
            while ((chunk = tinyasr_file_next(f)) != NULL) {
                extract_json_texts(chunk, &out, &out_len, &out_cap);
            }
            tinyasr_file_free(f);
        }
    }

    pthread_mutex_unlock(&g_lock);

    (*env)->ReleaseFloatArrayElements(env, pcm16k, samples, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, modelPath, path);

    if (!out || out_len == 0) {
        free(out);
        return NULL;
    }
    jstring result = (*env)->NewStringUTF(env, out);
    free(out);
    return result;
}
