/* Plays recordings from the SD card through the speaker connector. */
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

#include "esp_heap_caps.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"

#include "app.h"

static const char *TAG = "player";

#define FRAMES 512

static QueueHandle_t s_requests;
static atomic_bool s_stop;

/* Recordings move to the "sent" folder after upload, so look there too. */
static FILE *open_recording(const char *path, char *found, size_t size)
{
    FILE *f = fopen(path, "rb");
    if (f) {
        strlcpy(found, path, size);
        return f;
    }
    const char *name = strrchr(path, '/');
    snprintf(found, size, SENT_DIR "%s", name ? name : "/");
    return fopen(found, "rb");
}

static float boost_gain(int boost_db)
{
    return boost_db > 0 ? powf(10.0f, boost_db / 20.0f) : 1.0f;
}

/* Boosted peaks are rounded off smoothly instead of hard-clipping, which would crackle. */
static int16_t soft_clip(float x)
{
    const float knee = 24000.0f, room = 32767.0f - knee;
    float a = fabsf(x);
    if (a > knee) {
        float over = (a - knee) / room;
        a = knee + room * over / (1.0f + over);
    }
    return (int16_t)(x < 0 ? -a : a);
}

static void play_file(const char *requested, int16_t *mono, int16_t *stereo)
{
    char path[96];
    FILE *f = open_recording(requested, path, sizeof(path));
    if (!f) {
        app_message("Recording not found");
        return;
    }
    struct stat st;
    fstat(fileno(f), &st);
    long data_bytes = st.st_size > WAV_HEADER_BYTES ? st.st_size - WAV_HEADER_BYTES : 0;
    /* Play only the audio: finished files end with a short time tag after it. */
    uint8_t header[WAV_HEADER_BYTES];
    if (fread(header, 1, sizeof(header), f) == sizeof(header) && memcmp(header + 36, "data", 4) == 0) {
        long declared = header[40] | header[41] << 8 | header[42] << 16 | (long)header[43] << 24;
        if (declared > 0 && declared < data_bytes) {
            data_bytes = declared;
        }
    }
    fseek(f, WAV_HEADER_BYTES, SEEK_SET);

    esp_codec_dev_handle_t mic, speaker;
    if (!audio_acquire(&mic, &speaker)) {
        fclose(f);
        app_message("Speaker failed to start");
        return;
    }
    int applied_volume = setting_get(SET_VOLUME);
    esp_codec_dev_set_out_vol(speaker, applied_volume);
    esp_codec_dev_set_out_mute(speaker, false);

    strlcpy(g_app.playing_path, path, sizeof(g_app.playing_path));
    atomic_store(&g_app.play_total_ms, (int)(data_bytes * 1000 / (2 * SAMPLE_RATE)));
    atomic_store(&g_app.play_ms, 0);
    atomic_store(&g_app.playing, true);
    ESP_LOGI(TAG, "Playing %s", path);

    long played = 0;
    size_t n;
    while (!atomic_load(&s_stop) && played < data_bytes &&
           (n = fread(mono, sizeof(int16_t),
                      (size_t)(data_bytes - played) / 2 < FRAMES ? (size_t)(data_bytes - played) / 2 : FRAMES,
                      f)) > 0) {
        /* Boost quiet recordings, then send the same sound to both sides of the stereo bus. */
        float gain = boost_gain(setting_get(SET_BOOST));
        for (size_t i = 0; i < n; i++) {
            int16_t s = gain > 1.0f ? soft_clip(mono[i] * gain) : mono[i];
            stereo[2 * i] = stereo[2 * i + 1] = s;
        }
        if (esp_codec_dev_write(speaker, stereo, n * 2 * sizeof(int16_t)) != ESP_CODEC_DEV_OK) {
            app_message("Playback failed");
            break;
        }
        played += n * sizeof(int16_t);
        atomic_store(&g_app.play_ms, (int)(played * 1000 / (2 * SAMPLE_RATE)));
        int volume = setting_get(SET_VOLUME);
        if (volume != applied_volume) {
            esp_codec_dev_set_out_vol(speaker, volume);
            applied_volume = volume;
        }
    }
    fclose(f);
    audio_release();
    atomic_store(&g_app.playing, false);
    g_app.playing_path[0] = '\0';
}

static void player_task(void *arg)
{
    int16_t *mono = heap_caps_malloc(FRAMES * sizeof(int16_t), MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    int16_t *stereo = heap_caps_malloc(FRAMES * 2 * sizeof(int16_t), MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
    assert(mono && stereo);
    char path[96];
    for (;;) {
        xQueueReceive(s_requests, path, portMAX_DELAY);
        atomic_store(&s_stop, false);
        play_file(path, mono, stereo);
    }
}

void player_play(const char *path)
{
    if (atomic_load(&g_app.recording)) {
        app_message("Stop recording to play");
        return;
    }
    char request[96];
    strlcpy(request, path, sizeof(request));
    player_stop();
    xQueueOverwrite(s_requests, request);
}

void player_stop(void)
{
    if (!atomic_load(&g_app.playing)) {
        return;
    }
    atomic_store(&s_stop, true);
    for (int i = 0; i < 50 && atomic_load(&g_app.playing); i++) {
        vTaskDelay(pdMS_TO_TICKS(10));
    }
}

void player_stop_soon(void)
{
    if (atomic_load(&g_app.playing)) {
        atomic_store(&s_stop, true);
    }
}

void player_start_task(void)
{
    s_requests = xQueueCreate(1, 96);
    xTaskCreatePinnedToCore(player_task, "player", 4 * 1024, NULL, 5, NULL, 1);
}
