if(NOT CMAKE_BUILD_EARLY_EXPANSION)
    include(opus.cmake)
    set(opus_include_dirs "${opus_root}" "${opus_root}/include" "${opus_root}/celt"
        "${opus_root}/silk" "${opus_root}/silk/fixed")
endif()

idf_component_register(
    SRCS "main.c" "p4_config.c" "flash_log.c" "flash_log_store.c" "cellular_health.c" "ec20_status.c" "audio.c" "connection_voice.c" "camera.c" "rtc.c" "steering.c" "motor.c" "lights.c"
         ${opus_main_sources} ${opus_celt_sources} ${opus_silk_sources} ${opus_fixed_sources}
    INCLUDE_DIRS "."
    PRIV_INCLUDE_DIRS ${opus_include_dirs}
    EMBED_FILES "prompts/voice_boot.pcm" "prompts/voice_network_up.pcm"
                "prompts/voice_server_up.pcm" "prompts/voice_disconnected.pcm"
                "prompts/voice_help.pcm" "prompts/voice_usb_missing.pcm"
                "prompts/voice_sim_pin.pcm"
    REQUIRES nvs_flash esp_partition esp_app_format esp_netif esp_event esp_driver_i2s esp_driver_i2c esp_driver_gpio esp_driver_isp esp_driver_ledc esp_timer mbedtls esp_psram lwip
)

target_compile_definitions(${COMPONENT_LIB} PRIVATE OPUS_BUILD FIXED_POINT DISABLE_FLOAT_API VAR_ARRAYS)
set_property(SOURCE p4_config.c APPEND PROPERTY COMPILE_DEFINITIONS P4_GENERIC_FIRMWARE=$<BOOL:${P4_GENERIC_FIRMWARE}>)
set_property(SOURCE rtc.c APPEND PROPERTY COMPILE_DEFINITIONS P4_TURN_FIRST=$<BOOL:${P4_TURN_FIRST}>)
if(IDF_VERSION_MAJOR GREATER_EQUAL 6)
    # Opus is compiled without its generated config.h. The SDK's libc supplies lrintf.
    target_compile_definitions(${COMPONENT_LIB} PRIVATE HAVE_LRINTF)
endif()
target_link_libraries(${COMPONENT_LIB} INTERFACE "-Wl,--wrap=esp_isp_new_processor")
