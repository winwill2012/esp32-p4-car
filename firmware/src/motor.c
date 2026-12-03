#include "driver/ledc.h"
#include "esp_check.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "intercom.h"

#define ESC_GPIO 15
#define ESC_PWM_HZ 50
#define ESC_PWM_BITS 14
#define ESC_NEUTRAL_US 1500
#define ESC_TRAVEL_US 400
#define ESC_ARM_US 2000000
#define ESC_REVERSAL_PAUSE_US 250000

static const char *TAG = "motor";
static QueueHandle_t commands;

typedef struct {
    int position;
    int64_t expires_at;
} motor_command_t;

static uint32_t esc_duty(int pulse_us)
{
    const uint32_t period_us = 1000000 / ESC_PWM_HZ;
    return ((uint32_t)pulse_us * (1U << ESC_PWM_BITS) + period_us / 2) / period_us;
}

static void motor_task(void *arg)
{
    const int64_t armed_at = esp_timer_get_time() + ESC_ARM_US;
    motor_command_t target = {0};
    int applied = 0;
    int last_direction = 0;
    int64_t neutral_since = 0;
    while (true) {
        xQueueReceive(commands, &target, pdMS_TO_TICKS(10));
        const int64_t now = esp_timer_get_time();
        int position = now >= armed_at && now < target.expires_at ? target.position : 0;
        int direction = (position > 0) - (position < 0);
        if (direction && direction == -last_direction &&
            (applied || now - neutral_since < ESC_REVERSAL_PAUSE_US)) position = 0;
        if (position == applied) continue;

        // This car moves forward as the ESC pulse gets shorter.
        const int pulse_us = ESC_NEUTRAL_US - position * ESC_TRAVEL_US / 100;
        esp_err_t result = ledc_set_duty(LEDC_LOW_SPEED_MODE, LEDC_CHANNEL_1, esc_duty(pulse_us));
        if (result == ESP_OK) result = ledc_update_duty(LEDC_LOW_SPEED_MODE, LEDC_CHANNEL_1);
        if (result != ESP_OK) {
            ESP_LOGE(TAG, "ESC PWM update failed: %s", esp_err_to_name(result));
            continue;
        }
        if (position) last_direction = direction;
        else neutral_since = now;
        if (!applied || !position) {
            ESP_LOGI(TAG, "GPIO%d pulse %d us (%s)", ESC_GPIO, pulse_us,
                     position > 0 ? "forward" : position < 0 ? "reverse" :
                     target.position && now >= target.expires_at ? "timeout" : "neutral");
        }
        applied = position;
    }
}

esp_err_t motor_setup(void)
{
    const ledc_timer_config_t timer = {
        .speed_mode = LEDC_LOW_SPEED_MODE, .timer_num = LEDC_TIMER_1,
        .duty_resolution = LEDC_TIMER_14_BIT, .freq_hz = ESC_PWM_HZ, .clk_cfg = LEDC_AUTO_CLK,
    };
    const ledc_channel_config_t channel = {
        .gpio_num = ESC_GPIO, .speed_mode = LEDC_LOW_SPEED_MODE, .channel = LEDC_CHANNEL_1,
        .timer_sel = LEDC_TIMER_1, .duty = esc_duty(ESC_NEUTRAL_US),
    };
    ESP_RETURN_ON_ERROR(ledc_timer_config(&timer), TAG, "Configure ESC PWM timer");
    ESP_RETURN_ON_ERROR(ledc_channel_config(&channel), TAG, "Configure ESC PWM channel");
    commands = xQueueCreate(1, sizeof(motor_command_t));
    if (!commands) return ESP_ERR_NO_MEM;
    if (xTaskCreate(motor_task, "motor", 3072, NULL, 6, NULL) != pdPASS) {
        vQueueDelete(commands);
        commands = NULL;
        return ESP_ERR_NO_MEM;
    }
    ESP_LOGI(TAG, "GPIO%d ESC PWM ready at %d Hz, neutral %d us", ESC_GPIO, ESC_PWM_HZ, ESC_NEUTRAL_US);
    return ESP_OK;
}

void motor_set(int position, uint32_t valid_ms)
{
    const motor_command_t command = {
        .position = position,
        .expires_at = esp_timer_get_time() + (int64_t)valid_ms * 1000,
    };
    xQueueOverwrite(commands, &command);
}
