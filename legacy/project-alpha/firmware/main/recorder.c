/* Records the two front microphones, cleaned up by ESP-SR, to WAV files on the SD card.
 *
 * Files are written as NAME.wav.tmp and renamed to NAME.wav when complete, so the uploader
 * only ever sees finished recordings. The header is refreshed every few seconds, and any
 * .tmp left by a power cut is repaired at the next boot.
 */
#include <dirent.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "bsp/esp-bsp.h"
#include "esp_afe_config.h"
#include "esp_afe_sr_models.h"
#include "esp_codec_dev.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_vfs_fat.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "model_path.h"
#include "nvs.h"

#include "app.h"

static const char *TAG = "recorder";

#define CHECKPOINT_US (5 * 1000000LL)   /* refresh the WAV header this often */
#define MIN_FREE_MB 64                  /* stop before the card is completely full */

typedef struct __attribute__((packed)) {
    char riff[4];
    uint32_t riff_size;
    char wave[4];
    char fmt[4];
    uint32_t fmt_size;
    uint16_t format;
    uint16_t channels;
    uint32_t sample_rate;
    uint32_t byte_rate;
    uint16_t block_align;
    uint16_t bits;
    char data[4];
    uint32_t data_size;
} wav_header_t;

static TaskHandle_t s_task;
static atomic_bool s_want_recording;
static esp_codec_dev_handle_t s_mic;
static uint32_t s_boot_count;
static int s_file_seq;

/* `extra_bytes` counts chunks after the audio (the INFO tag added when a file is finished). */
static bool write_header(FILE *f, uint32_t data_bytes, uint32_t extra_bytes)
{
    wav_header_t h = {
        .riff = {'R', 'I', 'F', 'F'}, .riff_size = 36 + data_bytes + extra_bytes, .wave = {'W', 'A', 'V', 'E'},
        .fmt = {'f', 'm', 't', ' '}, .fmt_size = 16, .format = 1, .channels = 1,
        .sample_rate = SAMPLE_RATE, .byte_rate = SAMPLE_RATE * 2, .block_align = 2, .bits = 16,
        .data = {'d', 'a', 't', 'a'}, .data_size = data_bytes,
    };
    return fseek(f, 0, SEEK_SET) == 0 && fwrite(&h, sizeof(h), 1, f) == 1 && fseek(f, 0, SEEK_END) == 0;
}

/* Finish any recording interrupted by a power cut or crash. */
static void repair_partial_files(void)
{
    DIR *dir = opendir(REC_DIR);
    if (!dir) {
        return;
    }
    struct dirent *e;
    char tmp[300], wav[300];
    while ((e = readdir(dir)) != NULL) {
        size_t len = strlen(e->d_name);
        if (len < 9 || strcasecmp(e->d_name + len - 8, ".wav.tmp") != 0) {
            continue;
        }
        snprintf(tmp, sizeof(tmp), REC_DIR "/%s", e->d_name);
        snprintf(wav, sizeof(wav), REC_DIR "/%.*s", (int)(len - 4), e->d_name);
        struct stat st;
        if (stat(tmp, &st) != 0 || st.st_size <= (off_t)sizeof(wav_header_t)) {
            unlink(tmp);
            continue;
        }
        FILE *f = fopen(tmp, "r+b");
        if (f) {
            write_header(f, (uint32_t)(st.st_size - sizeof(wav_header_t)), 0);
            fclose(f);
            rename(tmp, wav);
            ESP_LOGW(TAG, "Recovered %s", wav);
        }
    }
    closedir(dir);
}

/* List recordings waiting on the card (for checking over USB) and remember the newest
 * one for "Play last". */
static void log_recordings(void)
{
    DIR *dir = opendir(REC_DIR);
    if (!dir) {
        return;
    }
    struct dirent *e;
    char path[300];
    time_t newest = 0;
    while ((e = readdir(dir)) != NULL) {
        struct stat st;
        snprintf(path, sizeof(path), REC_DIR "/%s", e->d_name);
        if (e->d_type == DT_REG && stat(path, &st) == 0) {
            ESP_LOGI(TAG, "On card: %s, %ld bytes (%.1f s)", e->d_name, (long)st.st_size,
                     (st.st_size - (long)sizeof(wav_header_t)) / (2.0 * SAMPLE_RATE));
            if (strlen(path) < sizeof(g_app.last_recording) && st.st_mtime >= newest) {
                newest = st.st_mtime;
                strlcpy(g_app.last_recording, path, sizeof(g_app.last_recording));
            }
        }
    }
    closedir(dir);
}

/* Names a new file by its local start time (time zone setting), e.g. REC-20261116-143205-MST, and fills
 * `started` with the same moment as "2026-11-16T14:32:05-07:00" (empty if the clock isn't set). */
static void make_file_name(char *out, size_t size, char *started, size_t started_size)
{
    time_t now = time(NULL);
    struct tm t;
    localtime_r(&now, &t);
    started[0] = '\0';
    if (t.tm_year + 1900 >= 2025) {
        strftime(out, size, "REC-%Y%m%d-%H%M%S-%Z", &t);
        char zone[8];
        strftime(zone, sizeof(zone), "%z", &t);  /* "+0530" */
        char stamp[24];
        strftime(stamp, sizeof(stamp), "%Y-%m-%dT%H:%M:%S", &t);
        snprintf(started, started_size, "%s%.3s:%.2s", stamp, zone, zone + 3);
    } else {
        /* Clock never set (no clock chip time and no Wi-Fi yet): number the files instead. */
        snprintf(out, size, "REC-B%04lu-%04d", (unsigned long)s_boot_count, s_file_seq);
    }
    s_file_seq++;
}

static void put_le32(FILE *f, uint32_t v)
{
    uint8_t b[4] = {v, v >> 8, v >> 16, v >> 24};
    fwrite(b, 1, 4, f);
}

/* Write one INFO sub-chunk; text is padded to an even length as RIFF requires. */
static uint32_t put_info(FILE *f, const char id[4], const char *text)
{
    uint32_t len = strlen(text) + 1;  /* include the terminating zero */
    fwrite(id, 1, 4, f);
    put_le32(f, len);
    fwrite(text, 1, len, f);
    if (len % 2) {
        fputc(0, f);
    }
    return 8 + len + (len % 2);
}

/* Append a LIST/INFO tag after the audio with the recording time (ICRD) and app name, which
 * audio players and tools like ffprobe show. Returns the bytes added. */
static uint32_t write_info_tag(FILE *f, const char *started)
{
    if (fseek(f, 0, SEEK_END) != 0) {
        return 0;
    }
    fwrite("LIST", 1, 4, f);
    long size_pos = ftell(f);
    put_le32(f, 0);
    fwrite("INFO", 1, 4, f);
    /* Where the recorder was as the file was finished (last GPS position and its age). */
    char where[96] = "GPS: no position";
    gps_info_t g;
    gps_get(&g);
    if (g.fix_ms) {
        snprintf(where, sizeof(where), "GPS %.7f,%.7f hdop %.1f age %llds", g.lat, g.lon, g.hdop,
                 (long long)((esp_log_timestamp() - g.fix_ms) / 1000));
    }
    uint32_t body = 4 + put_info(f, "ICRD", started) + put_info(f, "ISFT", "Project Alpha") +
                    put_info(f, "ICMT", where);
    fseek(f, size_pos, SEEK_SET);
    put_le32(f, body);
    fseek(f, 0, SEEK_END);
    return 8 + body;
}

static int sd_free_mb(void)
{
    uint64_t total = 0, free_bytes = 0;
    if (esp_vfs_fat_info(BSP_SD_MOUNT_POINT, &total, &free_bytes) != ESP_OK) {
        return -1;
    }
    return (int)(free_bytes / (1024 * 1024));
}

/* ---- audio front end (ESP-SR) --------------------------------------------------------
 *
 * Both microphones go through Espressif's voice-communication front end: neural noise
 * suppression (NSNet2), automatic gain, and neural voice detection (VADNet). It produces
 * one cleaned-up channel plus a speech/silence decision for every 32 ms block.
 */

static const esp_afe_sr_iface_t *s_afe;
static esp_afe_sr_data_t *s_afe_data;
static int s_feed_frames;
static srmodel_list_t *s_models;
static int s_afe_options = -1;  /* the settings the front end was built with */

/* (Re)builds the front end for the current settings. This mode can't switch noise
 * suppression or gain on and off while running, so a change takes effect from the next
 * recording. */
static bool afe_start(void)
{
    int wanted = setting_get(SET_NOISE_SUPPRESSION) * 2 + setting_get(SET_AUTO_GAIN) +
                 setting_get(SET_AUTO_GAIN_MAX) * 4;
    if (s_afe_data && wanted == s_afe_options) {
        return true;
    }
    if (s_afe_data) {
        s_afe->destroy(s_afe_data);
        s_afe_data = NULL;
    }
    ESP_LOGI(TAG, "Before front end: internal %u KB free (largest %u KB), DMA %u KB",
             heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024,
             heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL) / 1024,
             heap_caps_get_free_size(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL) / 1024);
    if (!s_models) {
        s_models = esp_srmodel_init("model");
    }
    srmodel_list_t *models = s_models;
    if (!models) {
        ESP_LOGE(TAG, "Speech models missing: flash the full build, including the model partition");
        return false;
    }
    /* Voice-communication mode takes one channel: the two microphones averaged. */
    afe_config_t *cfg = afe_config_init("M", models, AFE_TYPE_VC, AFE_MODE_HIGH_PERF);
    if (!cfg) {
        return false;
    }
    cfg->ns_init = setting_get(SET_NOISE_SUPPRESSION);
    cfg->afe_ns_mode = AFE_NS_MODE_NET;
    cfg->ns_model_name = esp_srmodel_filter(models, ESP_NSNET_PREFIX, NULL);
    cfg->vad_init = true;
    cfg->vad_mode = VAD_MODE_1;
    cfg->vad_model_name = esp_srmodel_filter(models, ESP_VADN_PREFIX, NULL);
    cfg->vad_min_noise_ms = 500;
    cfg->agc_init = setting_get(SET_AUTO_GAIN);
    cfg->agc_mode = AFE_AGC_MODE_WEBRTC;
    cfg->agc_compression_gain_db = setting_get(SET_AUTO_GAIN_MAX);
    cfg->agc_target_level_dbfs = 3;
    cfg->wakenet_init = false;
    cfg->aec_init = false;
    cfg->memory_alloc_mode = AFE_MEMORY_ALLOC_MORE_PSRAM;
    cfg->afe_perferred_core = 1;
    s_afe = esp_afe_handle_from_config(cfg);
    s_afe_data = s_afe ? s_afe->create_from_config(cfg) : NULL;
    afe_config_free(cfg);
    if (!s_afe_data) {
        ESP_LOGE(TAG, "Couldn't start the audio front end");
        return false;
    }
    s_afe_options = wanted;
    s_feed_frames = s_afe->get_feed_chunksize(s_afe_data);
    ESP_LOGI(TAG, "After front end: internal %u KB free (largest %u KB), DMA %u KB",
             heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024,
             heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL) / 1024,
             heap_caps_get_free_size(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL) / 1024);
    ESP_LOGI(TAG, "Audio front end ready: %d mics, %d frames per block",
             s_afe->get_feed_channel_num(s_afe_data), s_feed_frames);
    s_afe->print_pipeline(s_afe_data);
    return true;
}

/* ---- output files -------------------------------------------------------------------- */

typedef struct {
    FILE *f;
    char tmp_path[96], final_path[96], started[32];
    uint32_t data_bytes;
    int64_t opened_us, next_checkpoint_us;
} out_file_t;

static bool file_open(out_file_t *out)
{
    char base[48];
    make_file_name(base, sizeof(base), out->started, sizeof(out->started));
    snprintf(out->tmp_path, sizeof(out->tmp_path), REC_DIR "/%s.wav.tmp", base);
    snprintf(out->final_path, sizeof(out->final_path), REC_DIR "/%s.wav", base);
    out->f = fopen(out->tmp_path, "wb");
    if (!out->f) {
        app_message("Can't write to SD card");
        return false;
    }
    setvbuf(out->f, NULL, _IOFBF, 16 * 1024);
    out->data_bytes = 0;
    out->opened_us = esp_timer_get_time();
    out->next_checkpoint_us = out->opened_us + CHECKPOINT_US;
    ESP_LOGI(TAG, "Recording %s", out->final_path);
    return write_header(out->f, 0, 0);
}

static bool file_write(out_file_t *out, const int16_t *samples, size_t count)
{
    if (fwrite(samples, sizeof(int16_t), count, out->f) != count) {
        app_message("SD card write failed");
        return false;
    }
    out->data_bytes += count * sizeof(int16_t);
    if (esp_timer_get_time() >= out->next_checkpoint_us) {
        out->next_checkpoint_us = esp_timer_get_time() + CHECKPOINT_US;
        if (!write_header(out->f, out->data_bytes, 0) || fflush(out->f) != 0 || fsync(fileno(out->f)) != 0) {
            return false;
        }
        int free_mb = sd_free_mb();
        atomic_store(&g_app.sd_free_mb, free_mb);
        if (free_mb >= 0 && free_mb < MIN_FREE_MB) {
            app_message("SD card full - recording stopped");
            atomic_store(&s_want_recording, false);
        }
    }
    return true;
}

static bool file_close(out_file_t *out)
{
    if (!out->f) {
        return true;
    }
    uint32_t tag_bytes = (out->data_bytes && out->started[0]) ? write_info_tag(out->f, out->started) : 0;
    bool ok = write_header(out->f, out->data_bytes, tag_bytes);
    ok = fclose(out->f) == 0 && ok;
    out->f = NULL;
    if (out->data_bytes == 0) {
        unlink(out->tmp_path);
    } else if (rename(out->tmp_path, out->final_path) != 0) {
        ok = false;
    } else {
        strlcpy(g_app.last_recording, out->final_path, sizeof(g_app.last_recording));
    }
    return ok;
}

/* ---- writer: cleaned audio to files, skipping long silences ------------------------- */

static TaskHandle_t s_writer_task;
static SemaphoreHandle_t s_writer_done;
static atomic_bool s_session_active;
static int64_t s_session_start_us;

/* Loudness meter: averages a few seconds of audio and reports dBFS (0 = full scale). */
typedef struct {
    double sum_sq;
    uint32_t count;
} meter_t;

static void meter_add(meter_t *m, const int16_t *samples, size_t count, atomic_int *out, const char *name)
{
    for (size_t i = 0; i < count; i++) {
        m->sum_sq += (double)samples[i] * samples[i];
    }
    m->count += count;
    if (m->count >= 3 * SAMPLE_RATE) {
        double rms = sqrt(m->sum_sq / m->count);
        int db = rms < 1 ? -90 : (int)lround(20 * log10(rms / 32768.0));
        atomic_store(out, db);
        ESP_LOGI(TAG, "LEVEL %s=%d dBFS", name, db);
        m->sum_sq = 0;
        m->count = 0;
    }
}

static int block_level(const int16_t *samples, size_t count)
{
    double sum_sq = 0;
    for (size_t i = 0; i < count; i++) {
        sum_sq += (double)samples[i] * samples[i];
    }
    double rms = count ? sqrt(sum_sq / count) : 0;
    int level = rms < 1 ? 0 : (int)((20 * log10(rms / 32768.0) + 60) * 100 / 60);
    return level < 0 ? 0 : level > 100 ? 100 : level;
}

/* Writes speech, plus pauses shorter than the "skip silence after" setting so speech keeps
 * its natural rhythm. Longer silences are left out entirely. A file is closed after the
 * "new file every" time even if it's mostly been waiting, so it can upload. */
static void record_session(void)
{
    out_file_t out = {0};
    bool writing = false;
    int64_t last_speech_us = 0;
    uint32_t saved_samples = 0;
    meter_t speech_meter = {0};

    while (atomic_load(&s_session_active)) {
        afe_fetch_result_t *r = s_afe->fetch_with_delay(s_afe_data, pdMS_TO_TICKS(100));
        if (!r || r->ret_value == ESP_FAIL || !r->data || r->data_size <= 0) {
            continue;
        }
        int64_t now = esp_timer_get_time();
        size_t count = r->data_size / sizeof(int16_t);
        bool speech = r->vad_state == VAD_SPEECH;
        if (speech) {
            meter_add(&speech_meter, r->data, count, &g_app.speech_dbfs, "speech");
        }
        int skip_after_s = setting_get(SET_SKIP_SILENCE);
        atomic_store(&g_app.level, block_level(r->data, count));
        atomic_store(&g_app.rec_seconds, (int)((now - s_session_start_us) / 1000000));

        bool keep;
        const int16_t *lead_in = NULL;
        size_t lead_in_count = 0;
        if (skip_after_s == 0) {
            keep = true;
        } else if (speech) {
            if (!writing && r->vad_cache_size > 0) {
                /* The detector reacts a moment late; this is the audio just before. */
                lead_in = r->vad_cache;
                lead_in_count = r->vad_cache_size / sizeof(int16_t);
            }
            last_speech_us = now;
            keep = true;
        } else {
            keep = writing && now - last_speech_us < skip_after_s * 1000000LL;
        }

        if (out.f && now - out.opened_us >= setting_get(SET_FILE_MINUTES) * 60LL * 1000000LL) {
            if (!file_close(&out)) {
                atomic_store(&s_want_recording, false);
            }
        }
        if (keep) {
            bool ok = out.f || file_open(&out);
            ok = ok && (!lead_in || file_write(&out, lead_in, lead_in_count));
            ok = ok && file_write(&out, r->data, count);
            if (!ok) {
                atomic_store(&s_want_recording, false);
            }
            saved_samples += count + lead_in_count;
            atomic_store(&g_app.saved_seconds, (int)(saved_samples / SAMPLE_RATE));
        }
        writing = keep;
        atomic_store(&g_app.voice_state, keep ? VOICE_SAVING : VOICE_WAITING);
    }
    if (!file_close(&out)) {
        app_message("Couldn't finish the last file");
    }
}

static void writer_task(void *arg)
{
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        record_session();
        xSemaphoreGive(s_writer_done);
    }
}

/* ---- capture: microphones into the front end ----------------------------------------- */

static void recorder_task(void *arg)
{
    meter_t mic_meter = {0};
    bool repaired = false;
    int16_t *block = NULL, *mono = NULL;
    int block_frames = 0;

    for (;;) {
        if (!atomic_load(&s_want_recording)) {
            ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
            continue;
        }
        if (!atomic_load(&g_app.sd_ok)) {
            app_message("Insert an SD card first");
            atomic_store(&s_want_recording, false);
            continue;
        }
        if (!repaired) {
            mkdir(REC_DIR, 0775);
            repair_partial_files();
            repaired = true;
        }
        if (!afe_start()) {
            app_message("Voice processing failed to start");
            atomic_store(&s_want_recording, false);
            continue;
        }
        if (block_frames != s_feed_frames) {
            heap_caps_free(block);
            heap_caps_free(mono);
            block = heap_caps_malloc(s_feed_frames * 2 * sizeof(int16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
            mono = heap_caps_malloc(s_feed_frames * sizeof(int16_t), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
            assert(block && mono);
            block_frames = s_feed_frames;
        }
        player_stop();  /* recording takes priority over playback */
        esp_codec_dev_handle_t speaker;
        if (!audio_acquire(&s_mic, &speaker)) {
            app_message("Microphone failed to start");
            atomic_store(&s_want_recording, false);
            continue;
        }
        s_afe->reset_buffer(s_afe_data);

        s_session_start_us = esp_timer_get_time();
        atomic_store(&g_app.rec_seconds, 0);
        atomic_store(&g_app.saved_seconds, 0);
        atomic_store(&g_app.voice_state, VOICE_WAITING);
        atomic_store(&g_app.recording, true);
        atomic_store(&s_session_active, true);
        xTaskNotifyGive(s_writer_task);

        while (atomic_load(&s_want_recording)) {
            if (esp_codec_dev_read(s_mic, block, s_feed_frames * 2 * sizeof(int16_t)) != ESP_CODEC_DEV_OK) {
                app_message("Microphone read failed");
                break;
            }
            for (int i = 0; i < s_feed_frames; i++) {
                mono[i] = (int16_t)(((int32_t)block[2 * i] + block[2 * i + 1]) / 2);
            }
            meter_add(&mic_meter, mono, s_feed_frames, &g_app.mic_dbfs, "mic");
            s_afe->feed(s_afe_data, mono);
        }
        atomic_store(&s_want_recording, false);
        atomic_store(&s_session_active, false);
        xSemaphoreTake(s_writer_done, portMAX_DELAY);  /* wait for the last file to close */

        audio_release();
        atomic_store(&g_app.recording, false);
        atomic_store(&g_app.level, 0);
        atomic_store(&g_app.voice_state, VOICE_IDLE);
        ESP_LOGI(TAG, "Stopped after %d s, %d s of it saved", atomic_load(&g_app.rec_seconds),
                 atomic_load(&g_app.saved_seconds));
    }
}

void recorder_toggle(void)
{
    atomic_store(&s_want_recording, !atomic_load(&s_want_recording));
    xTaskNotifyGive(s_task);
}

void recorder_stop_wait(void)
{
    if (atomic_load(&s_want_recording)) {
        atomic_store(&s_want_recording, false);
        xTaskNotifyGive(s_task);
    }
    /* The capture task clears `recording` once the last file is closed. */
    for (int i = 0; i < 100 && atomic_load(&g_app.recording); i++) {
        vTaskDelay(pdMS_TO_TICKS(50));
    }
}

void recorder_start_task(void)
{
    nvs_handle_t nvs;
    if (nvs_open("vrec", NVS_READWRITE, &nvs) == ESP_OK) {
        nvs_get_u32(nvs, "boots", &s_boot_count);
        nvs_set_u32(nvs, "boots", ++s_boot_count);
        nvs_commit(nvs);
        nvs_close(nvs);
    }
    if (atomic_load(&g_app.sd_ok)) {
        mkdir(REC_DIR, 0775);
        repair_partial_files();
        log_recordings();
    }
    s_writer_done = xSemaphoreCreateBinary();
    xTaskCreatePinnedToCore(writer_task, "rec-writer", 6 * 1024, NULL, 5, &s_writer_task, 1);
    xTaskCreatePinnedToCore(recorder_task, "recorder", 4 * 1024, NULL, 6, &s_task, 1);
}
