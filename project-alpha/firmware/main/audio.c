/* Owns the ES7210 microphones and ES8311 speaker codec. Both run on the same I2S bus with
 * the same format, as in Waveshare's examples, so they are always opened together and
 * handed to one user (recorder or player) at a time. */
#include "bsp/esp-bsp.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

#include "app.h"

static SemaphoreHandle_t s_lock;
static esp_codec_dev_handle_t s_mic, s_speaker;

void audio_init(void)
{
    s_lock = xSemaphoreCreateMutex();
}

bool audio_acquire(esp_codec_dev_handle_t *mic, esp_codec_dev_handle_t *speaker)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    if (!s_mic) {
        s_speaker = bsp_audio_codec_speaker_init();
        s_mic = bsp_audio_codec_microphone_init();
    }
    esp_codec_dev_sample_info_t fs = {.sample_rate = SAMPLE_RATE, .channel = 2, .bits_per_sample = 16};
    if (!s_mic || !s_speaker ||
        esp_codec_dev_open(s_speaker, &fs) != ESP_CODEC_DEV_OK ||
        esp_codec_dev_open(s_mic, &fs) != ESP_CODEC_DEV_OK) {
        xSemaphoreGive(s_lock);
        return false;
    }
    esp_codec_dev_set_out_mute(s_speaker, true);
    esp_codec_dev_set_in_gain(s_mic, setting_get(SET_MIC_GAIN));
    *mic = s_mic;
    *speaker = s_speaker;
    return true;
}

void audio_release(void)
{
    esp_codec_dev_set_out_mute(s_speaker, true);
    esp_codec_dev_close(s_mic);
    esp_codec_dev_close(s_speaker);
    xSemaphoreGive(s_lock);
}
