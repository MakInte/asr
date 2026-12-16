idf_component_register(
    SRCS "main.c" "audio.c" "recorder.c" "player.c" "uploader.c" "ui.c" "logo.c" "drive.c" "settings.c" "power.c" "gps.c" "tracker.c" "secrets.c"
    INCLUDE_DIRS "."
    REQUIRES esp_driver_i2c esp_driver_usb_serial_jtag esp_wifi esp_netif esp_event esp_http_client esp_timer nvs_flash fatfs esp_driver_gpio json esp-tls mbedtls bootloader_support
)
