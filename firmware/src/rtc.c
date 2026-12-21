#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include "freertos/FreeRTOS.h"
#include "freertos/idf_additions.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "esp_crt_bundle.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_peer.h"
#include "esp_peer_default.h"
#include "esp_websocket_client.h"
#include "audio_prompt.h"
#include "intercom.h"
#include "connection_voice.h"
#include "control_window.h"

#define SIGNAL_CAPACITY 16384
#define SESSION_ID_SIZE 36
typedef enum { CONTROL_STEERING, CONTROL_MOTOR, CONTROL_REVERSE_LIGHT, CONTROL_COUNT } drive_control_t;

typedef struct {
    char *data;
    unsigned epoch;
} signal_message_t;

typedef struct {
    uint32_t pts;
    unsigned generation;
    size_t size;
} media_frame_t;

typedef struct {
    media_frame_t frame;
    uint8_t data[AUDIO_PACKET_CAPACITY];
} encoded_audio_t;

static const char *TAG = "rtc";
static esp_websocket_client_handle_t signaling;
static esp_peer_handle_t peer;
static QueueHandle_t command_queue, audio_queue, video_queue;
static SemaphoreHandle_t video_slot, media_send_lock, control_lock;
static TaskHandle_t media_sender;
static uint8_t *video_buffer;
static char signal_buffer[SIGNAL_CAPACITY + 1];
static char session[SESSION_ID_SIZE + 1];
// Only this WSS start may drive the car, and only after its peer has connected.
static char requested_session[SESSION_ID_SIZE + 1];
static control_window_t control_windows[CONTROL_COUNT];
static atomic_uint peer_epoch;
static char turn_url[128], turn_user[96], turn_key[96];
static esp_peer_ice_server_cfg_t ice_server;
static bool supports_audio, supports_video, supports_steering, supports_motor, supports_lights;
static atomic_uint signaling_epoch, media_generation;
static atomic_uint last_signal_tick;
static atomic_bool signaling_online;
static atomic_bool media_active, peer_failed;
static atomic_bool relay_attempt_pending;

static void stop_controls(void)
{
    if (supports_steering) steering_set(0, 0);
    if (supports_motor) motor_set(0, 0);
    if (supports_lights) lights_reset();
}

static void set_media(bool active)
{
    if (atomic_load(&media_active) != active) {
        if (!active) {
            xSemaphoreTake(control_lock, portMAX_DELAY);
            atomic_store(&media_active, false);
            stop_controls();
            xSemaphoreGive(control_lock);
        }
        atomic_fetch_add(&media_generation, 1);
        if (supports_audio) audio_enable(active);
        if (supports_video) camera_enable(active);
        if (active) atomic_store(&media_active, true);
    }
}

void rtc_publish_audio(const uint8_t *data, size_t size, uint32_t pts)
{
    if (!atomic_load(&media_active) || !size || size > AUDIO_PACKET_CAPACITY) return;
    encoded_audio_t packet = {
        .frame = { .pts = pts, .generation = atomic_load(&media_generation), .size = size },
    };
    memcpy(packet.data, data, size);
    if (xQueueSend(audio_queue, &packet, 0) != pdPASS) {
        encoded_audio_t oldest;
        xQueueReceive(audio_queue, &oldest, 0);
        xQueueSend(audio_queue, &packet, 0);
    }
    xTaskNotifyGive(media_sender);
}

bool rtc_video_ready(void)
{
    return atomic_load(&media_active) && uxSemaphoreGetCount(video_slot) != 0;
}

void rtc_publish_video(const uint8_t *data, size_t size, uint32_t pts)
{
    if (!atomic_load(&media_active) || !size || size > VIDEO_PACKET_CAPACITY ||
        xSemaphoreTake(video_slot, 0) != pdTRUE) return;
    media_frame_t frame = { .pts = pts, .generation = atomic_load(&media_generation), .size = size };
    memcpy(video_buffer, data, size);
    if (xQueueSend(video_queue, &frame, 0) != pdPASS) xSemaphoreGive(video_slot);
    else xTaskNotifyGive(media_sender);
}

static int send_signal(const char *kind, const uint8_t *payload, size_t size)
{
    if (!session[0] || atomic_load(&peer_epoch) != atomic_load(&signaling_epoch) ||
        !esp_websocket_client_is_connected(signaling)) return -1;
    char prefix[64];
    int prefix_size = snprintf(prefix, sizeof(prefix), "%s %s%s", kind, session, size ? "\n" : "");
    if (prefix_size < 0 || prefix_size >= sizeof(prefix) || size + prefix_size > SIGNAL_CAPACITY) return -1;
    char *message = malloc(prefix_size + size);
    if (!message) return -1;
    memcpy(message, prefix, prefix_size);
    if (size) memcpy(message + prefix_size, payload, size);
    int sent = esp_websocket_client_send_text(signaling, message, prefix_size + size, pdMS_TO_TICKS(800));
    free(message);
    return sent == prefix_size + size ? 0 : -1;
}

static int peer_message(esp_peer_msg_t *message, void *ctx)
{
    if (message->size <= 0 || !message->data) return 0;
    size_t size = message->size;
    if (message->data[size - 1] == 0) --size;
    if (message->type == ESP_PEER_MSG_TYPE_SDP) {
        ESP_LOGI(TAG, "Sending SDP offer, %u bytes", size);
        return send_signal("offer", message->data, size);
    }
    if (message->type == ESP_PEER_MSG_TYPE_CANDIDATE) return send_signal("candidate", message->data, size);
    return 0;
}

static void fail_peer(void)
{
    // Revoke control before sending a failure notification, which can block.
    atomic_store(&peer_failed, true);
    set_media(false);
}

static int peer_state(esp_peer_state_t state, void *ctx)
{
    if (state <= ESP_PEER_STATE_CONNECT_FAILED) ESP_LOGI(TAG, "Peer state %d", state);
    if (state == ESP_PEER_STATE_CONNECTED) {
        if (atomic_load(&peer_failed) || atomic_load(&peer_epoch) != atomic_load(&signaling_epoch)) return 0;
        atomic_store(&relay_attempt_pending, false);
        set_media(true);
        if (supports_steering || supports_lights) send_signal("steering-ready", NULL, 0);
        if (supports_motor) send_signal("motor-ready", NULL, 0);
        if (supports_lights) send_signal("lights-ready", NULL, 0);
        if (supports_audio) send_signal("help-ready", NULL, 0);
    } else if (state == ESP_PEER_STATE_VIDEO_PLI_RECEIVED && supports_video) {
        camera_request_keyframe();
    } else if (state == ESP_PEER_STATE_DISCONNECTED || state == ESP_PEER_STATE_CONNECT_FAILED ||
               state == ESP_PEER_STATE_CLOSED) {
        fail_peer();
    }
    return 0;
}

static int peer_audio(esp_peer_audio_frame_t *frame, void *ctx)
{
    if (supports_audio && frame->size > 0) audio_receive_opus(frame->data, frame->size);
    return 0;
}

static int peer_remb(esp_peer_remb_report_t *report, void *ctx)
{
    camera_receiver_bandwidth(report->bitrate);
    return 0;
}

static void close_peer(void)
{
    set_media(false);
    xSemaphoreTake(media_send_lock, portMAX_DELAY);
    if (peer) {
        esp_peer_close(peer);
        peer = NULL;
    }
    xSemaphoreGive(media_send_lock);
    atomic_store(&peer_failed, false);
    session[0] = '\0';
}

static int open_peer(void)
{
    camera_receiver_bandwidth(0);
    ice_server = (esp_peer_ice_server_cfg_t) {
        .stun_url = turn_url, .user = turn_user, .psw = turn_key,
    };
    // A direct-only session supplies a stun: URL. An unsuccessful fast attempt
    // must give the next peer all candidates, including the direct paths.
    bool fast_relay = P4_TURN_FIRST && strncmp(turn_url, "turn:", 5) == 0 &&
                      !atomic_load(&relay_attempt_pending);
    atomic_store(&relay_attempt_pending, fast_relay);
    ESP_LOGI(TAG, "ICE pairing: %s", fast_relay ? "TURN first" : "all candidates");
    esp_peer_default_cfg_t options = {
        // Keep the original receive window for direct connections and fallback attempts.
        .agent_recv_timeout = fast_relay ? 150 : 500, .keep_role = true, .alive_binding_retries = 3,
    };
    esp_peer_cfg_t config = {
        .server_lists = &ice_server, .server_num = 1,
        .role = ESP_PEER_ROLE_CONTROLLING,
        .ice_trans_policy = fast_relay ? ESP_PEER_ICE_TRANS_POLICY_RELAY : ESP_PEER_ICE_TRANS_POLICY_ALL,
        .audio_info = { .codec = ESP_PEER_AUDIO_CODEC_OPUS, .sample_rate = 48000, .channel = 2 },
        .video_info = {
            .codec = ESP_PEER_VIDEO_CODEC_H264, .width = camera_width(),
            .height = camera_height(), .fps = VIDEO_FPS,
        },
        .audio_dir = supports_audio ? ESP_PEER_MEDIA_DIR_SEND_RECV : ESP_PEER_MEDIA_DIR_NONE,
        .video_dir = supports_video ? ESP_PEER_MEDIA_DIR_SEND_ONLY : ESP_PEER_MEDIA_DIR_NONE,
        .no_auto_reconnect = true, .extra_cfg = &options, .extra_size = sizeof(options),
        .on_state = peer_state, .on_msg = peer_message, .on_audio_data = peer_audio,
        .on_remb = supports_video ? peer_remb : NULL,
    };
    int result = esp_peer_open(&config, esp_peer_get_default_impl(), &peer);
    return result == ESP_PEER_ERR_NONE ? esp_peer_new_connection(peer) : result;
}

static void receive_drive(const char *payload, drive_control_t control)
{
    int position, end = 0;
    long long sent_ms;
    char separator;
    if (sscanf(payload, "%4d%c%16lld%n", &position, &separator, &sent_ms, &end) != 3 ||
        separator != ' ' || payload[end] || position < -100 || position > 100) {
        if (control == CONTROL_MOTOR) ESP_LOGW(TAG, "Invalid motor command");
        return;
    }
    struct timeval now;
    gettimeofday(&now, NULL);
    const int64_t now_ms = (int64_t)now.tv_sec * 1000 + now.tv_usec / 1000;
    const int64_t now_us = esp_timer_get_time();
    const int remaining_ms = control_valid_ms(&control_windows[control], position, sent_ms, now_ms, now_us);
    if (remaining_ms < 0) {
        static int64_t last_warning_us;
        if (control == CONTROL_MOTOR && now_us - last_warning_us >= 1000000) {
            ESP_LOGW(TAG, "Motor command expired or out of order: age=%lld ms", (long long)(now_ms - sent_ms));
            last_warning_us = now_us;
        }
        return;
    }
    if (control == CONTROL_STEERING) {
        if (supports_steering) steering_set(position, remaining_ms);
        if (supports_lights) lights_turn(position, remaining_ms);
    } else {
        if (control == CONTROL_MOTOR) motor_set(position, remaining_ms);
        if (supports_lights) lights_reverse(position < 0, remaining_ms);
    }
}

static void process_signal(char *text, unsigned epoch)
{
    char *next = text;
    const char *heading = strsep(&next, "\n");
    const char *id = strchr(heading, ' ');
    if (!id || strlen(++id) != SESSION_ID_SIZE) return;
    if (strncmp(heading, "start ", 6) == 0 && next) {
        const char *url = strsep(&next, "\n");
        const char *user = strsep(&next, "\n");
        const char *key = strsep(&next, "\n");
        if (!url || !user || !key || strlen(url) >= sizeof(turn_url) ||
            strlen(user) >= sizeof(turn_user) || strlen(key) >= sizeof(turn_key)) return;
        close_peer();
        atomic_store(&peer_epoch, epoch);
        strcpy(session, id);
        strcpy(turn_url, url);
        strcpy(turn_user, user);
        strcpy(turn_key, key);
        const bool standard = camera_set_standard(supports_video && next && strcmp(next, "sd") == 0);
        if (supports_video) {
            const char *quality = standard ? "sd" : (camera_supports_standard() ? "hd" : "hd-only");
            send_signal("video-quality", (const uint8_t *)quality, strlen(quality));
        }
        int result = open_peer();
        if (result != ESP_PEER_ERR_NONE) {
            ESP_LOGW(TAG, "Start WebRTC failed: %d", result);
            fail_peer();
            send_signal("failed", NULL, 0);
            close_peer();
        }
    } else if (peer && strcmp(id, session) == 0) {
        if (strncmp(heading, "answer ", 7) == 0 && next) {
            esp_peer_msg_t message = { .type = ESP_PEER_MSG_TYPE_SDP, .data = (uint8_t *)next, .size = strlen(next) };
            int result = esp_peer_send_msg(peer, &message);
            if (result != ESP_PEER_ERR_NONE) fail_peer();
        } else if (next && strncmp(heading, "headlight ", 10) == 0 && supports_lights &&
                   (strcmp(next, "0") == 0 || strcmp(next, "1") == 0)) {
            xSemaphoreTake(control_lock, portMAX_DELAY);
            bool valid = atomic_load(&media_active) && epoch == atomic_load(&signaling_epoch) &&
                         epoch == atomic_load(&peer_epoch);
            if (valid) lights_headlight(next[0] == '1');
            xSemaphoreGive(control_lock);
            if (valid) send_signal("headlight-state", (const uint8_t *)next, 1);
        } else if (!next && strncmp(heading, "request-help ", 13) == 0 && supports_audio) {
            xSemaphoreTake(control_lock, portMAX_DELAY);
            bool valid = atomic_load(&media_active) && epoch == atomic_load(&signaling_epoch) &&
                         epoch == atomic_load(&peer_epoch);
            bool queued = valid && audio_prompt_play(AUDIO_PROMPT_HELP);
            xSemaphoreGive(control_lock);
            if (valid) send_signal(queued ? "help-ack" : "help-unavailable", NULL, 0);
        }
    }
}

static void transfer_media(void)
{
    bool active = atomic_load(&media_active) &&
                  atomic_load(&peer_epoch) == atomic_load(&signaling_epoch) && peer;
    unsigned generation = atomic_load(&media_generation);
    encoded_audio_t audio;
    for (unsigned i = 0; i < 4 && xQueueReceive(audio_queue, &audio, 0) == pdTRUE; ++i) {
        if (active && audio.frame.generation == generation) {
            esp_peer_audio_frame_t packet = { .data = audio.data, .size = audio.frame.size, .pts = audio.frame.pts };
            esp_peer_send_audio(peer, &packet);
        }
    }
    media_frame_t video;
    if (xQueueReceive(video_queue, &video, 0) == pdTRUE) {
        if (active && video.generation == generation) {
            esp_peer_video_frame_t packet = { .data = video_buffer, .size = video.size, .pts = video.pts };
            if (esp_peer_send_video(peer, &packet) != ESP_PEER_ERR_NONE) camera_request_keyframe();
        }
        xSemaphoreGive(video_slot);
    }
}

static void media_send_task(void *arg)
{
    while (true) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        do {
            xSemaphoreTake(media_send_lock, portMAX_DELAY);
            transfer_media();
            xSemaphoreGive(media_send_lock);
        } while (uxQueueMessagesWaiting(audio_queue));
    }
}

static void rtc_task(void *arg)
{
    while (true) {
        if (peer && atomic_load(&peer_epoch) != atomic_load(&signaling_epoch)) close_peer();
        signal_message_t command;
        if (xQueueReceive(command_queue, &command, peer ? 0 : portMAX_DELAY) == pdTRUE) {
            if (command.epoch == atomic_load(&signaling_epoch) && atomic_load(&signaling_online)) {
                process_signal(command.data, command.epoch);
            }
            free(command.data);
        }
        if (peer && atomic_load(&peer_failed)) {
            send_signal("failed", NULL, 0);
            close_peer();
        }
        if (peer) esp_peer_main_loop(peer);
        vTaskDelay(1);
    }
}

bool rtc_signaling_recent(void)
{
    return atomic_load(&signaling_online) &&
           (TickType_t)(xTaskGetTickCount() - atomic_load(&last_signal_tick)) < pdMS_TO_TICKS(30000);
}

// Called with control_lock held. Stop outputs before accepting the next owner.
static void change_control_session(const char *id)
{
    atomic_fetch_add(&signaling_epoch, 1);
    if (atomic_load(&media_active)) stop_controls();
    memset(control_windows, 0, sizeof(control_windows));
    if (id) memcpy(requested_session, id, sizeof(requested_session));
    else requested_session[0] = '\0';
}

// The peer task can wait on ICE/DTLS. Dispatch movement from the WSS task
// to the actuator mailboxes in wire order. Only slow signaling goes on the queue.
static bool route_signal(const char *kind, const char *id, const char *payload)
{
    if (!atomic_load(&signaling_online)) return false;
    if (strcmp(kind, "start") == 0 && payload) {
        change_control_session(id);
        return true;
    }
    if (strcmp(id, requested_session) != 0) return false;
    if (!payload) {
        if (strcmp(kind, "stop") == 0) change_control_session(NULL);
        return strcmp(kind, "request-help") == 0 && supports_audio && atomic_load(&media_active) &&
               atomic_load(&peer_epoch) == atomic_load(&signaling_epoch);
    }
    if (strcmp(kind, "answer") == 0 || strcmp(kind, "headlight") == 0) return true;
    if (!atomic_load(&media_active) || atomic_load(&peer_failed) ||
        atomic_load(&peer_epoch) != atomic_load(&signaling_epoch)) return false;
    if (strcmp(kind, "steer") == 0) receive_drive(payload, CONTROL_STEERING);
    else if (strcmp(kind, "drive") == 0 && supports_motor) receive_drive(payload, CONTROL_MOTOR);
    else if (strcmp(kind, "throttle") == 0 && supports_lights) receive_drive(payload, CONTROL_REVERSE_LIGHT);
    return false;
}

static void dispatch_signal(char *text)
{
    char *space = strchr(text, ' ');
    if (!space) return;
    char *id = space + 1;
    char *newline = strchr(id, '\n');
    size_t id_len = newline ? (size_t)(newline - id) : strlen(id);
    if (id_len != SESSION_ID_SIZE) return;
    *space = '\0';
    if (newline) *newline = '\0';
    const char *payload = newline ? newline + 1 : NULL;
    xSemaphoreTake(control_lock, portMAX_DELAY);
    bool queue = route_signal(text, id, payload);
    unsigned epoch = atomic_load(&signaling_epoch);
    xSemaphoreGive(control_lock);
    if (!queue) return;
    if (strcmp(text, "start") == 0) {
        // A new start supersedes all queued messages from the previous peer.
        signal_message_t obsolete;
        while (xQueueReceive(command_queue, &obsolete, 0) == pdTRUE) free(obsolete.data);
    }
    *space = ' ';
    if (newline) *newline = '\n';
    signal_message_t message = { .data = strdup(text), .epoch = epoch };
    if (!message.data || xQueueSend(command_queue, &message, 0) != pdPASS) {
        free(message.data);
        ESP_LOGW(TAG, "WebRTC signaling queue could not accept message");
    }
}

static void signaling_event(void *arg, esp_event_base_t base, int32_t event, void *data)
{
    if (event == WEBSOCKET_EVENT_CONNECTED) {
        atomic_store(&last_signal_tick, xTaskGetTickCount());
        atomic_store(&signaling_online, true);
        ESP_LOGI(TAG, "WebRTC signaling connected");
        connection_voice_server(true);
        return;
    }
    if (event == WEBSOCKET_EVENT_DISCONNECTED || event == WEBSOCKET_EVENT_CLOSED || event == WEBSOCKET_EVENT_ERROR) {
        xSemaphoreTake(control_lock, portMAX_DELAY);
        bool was_online = atomic_exchange(&signaling_online, false);
        if (was_online) change_control_session(NULL);
        xSemaphoreGive(control_lock);
        if (was_online) {
            ESP_LOGW(TAG, "WebRTC signaling disconnected (event %d)", (int)event);
            connection_voice_server(false);
        }
        // The client sets the final error type after its initial ERROR callback.
        if (event != WEBSOCKET_EVENT_ERROR && data) {
            const esp_websocket_event_data_t *ws = data;
            bool transport_error = ws->error_handle.error_type == WEBSOCKET_ERROR_TYPE_TCP_TRANSPORT;
            ESP_LOGW(TAG, "WebSocket end: type=%d socket=%d tls=%d http=%d close=%d",
                     (int)ws->error_handle.error_type,
                     transport_error ? ws->error_handle.esp_transport_sock_errno : 0,
                     transport_error ? (int)ws->error_handle.esp_tls_last_esp_err : 0,
                     ws->error_handle.esp_ws_handshake_status_code, ws->close_status_code);
        }
        return;
    }
    if (event != WEBSOCKET_EVENT_DATA) return;
    atomic_store(&last_signal_tick, xTaskGetTickCount());
    const esp_websocket_event_data_t *part = data;
    if (part->op_code != 1 || part->payload_len <= 0 || part->payload_len > SIGNAL_CAPACITY ||
        part->data_len <= 0 || part->payload_offset < 0 ||
        part->payload_offset + part->data_len > part->payload_len) return;
    memcpy(signal_buffer + part->payload_offset, part->data_ptr, part->data_len);
    if (part->payload_offset + part->data_len == part->payload_len) {
        signal_buffer[part->payload_len] = '\0';
        dispatch_signal(signal_buffer);
    }
}

esp_err_t rtc_start(const char *uri, const char *headers, bool video, bool audio, bool steering, bool motor, bool lights)
{
    supports_video = video;
    supports_audio = audio;
    supports_steering = steering;
    supports_motor = motor;
    supports_lights = lights;
    // IDF can print the entire upgrade request, including Authorization, on write errors.
    esp_log_level_set("transport_ws", ESP_LOG_NONE);
    esp_log_level_set("AGENT", ESP_LOG_WARN);
    // Repeated packet reports must not stall the peer loop on a slow console.
    esp_log_level_set("PEER_DEF", ESP_LOG_WARN);
    command_queue = xQueueCreate(6, sizeof(signal_message_t));
    audio_queue = xQueueCreate(8, sizeof(encoded_audio_t));
    video_queue = xQueueCreate(1, sizeof(media_frame_t));
    video_slot = xSemaphoreCreateBinary();
    media_send_lock = xSemaphoreCreateMutex();
    control_lock = xSemaphoreCreateMutex();
    video_buffer = heap_caps_malloc(VIDEO_PACKET_CAPACITY, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!command_queue || !audio_queue || !video_queue || !video_slot ||
        !media_send_lock || !control_lock || !video_buffer) {
        return ESP_ERR_NO_MEM;
    }
    xSemaphoreGive(video_slot);
    const esp_websocket_client_config_t config = {
        .uri = uri, .headers = headers, .crt_bundle_attach = esp_crt_bundle_attach,
        .buffer_size = SIGNAL_CAPACITY, .task_stack = 6144, .network_timeout_ms = 4000,
        .enable_close_reconnect = true, .reconnect_timeout_ms = 2000,
        .ping_interval_sec = 10, .pingpong_timeout_sec = 15,
    };
    signaling = esp_websocket_client_init(&config);
    if (!signaling) return ESP_ERR_NO_MEM;
    ESP_ERROR_CHECK(esp_websocket_register_events(signaling, WEBSOCKET_EVENT_ANY, signaling_event, NULL));
    if (xTaskCreateWithCaps(media_send_task, "rtc_send", 16384, NULL, 7, &media_sender,
                            MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) != pdPASS) return ESP_ERR_NO_MEM;
    if (xTaskCreateWithCaps(rtc_task, "rtc", 98304, NULL, 6, NULL,
                            MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) != pdPASS) return ESP_ERR_NO_MEM;
    return esp_websocket_client_start(signaling);
}
