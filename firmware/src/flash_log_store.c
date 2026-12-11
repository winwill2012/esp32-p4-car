#include "flash_log_store.h"

#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include "esp_partition.h"
#include "esp_rom_crc.h"

enum { SECTOR_SIZE = 4096, SLOTS_PER_SECTOR = 15, FORMAT_VERSION = 1 };

/* The ESP32-P4 stores these fixed-width fields little-endian. */
typedef struct {
    uint8_t magic[4];
    uint16_t version;
    uint16_t header_size;
    uint32_t sequence;
    uint32_t crc;
} sector_header_t;

typedef struct {
    uint8_t magic[4];
    uint16_t length;
    uint16_t reserved;
    uint32_t crc;
    uint32_t reserved2;
    uint8_t payload[FLASH_LOG_STORE_MAX_RECORD];
} record_slot_t;

_Static_assert(offsetof(sector_header_t, crc) == 12, "sector CRC offset");
_Static_assert(offsetof(record_slot_t, crc) == 8, "record CRC offset");
_Static_assert(offsetof(record_slot_t, payload) == 16, "record payload offset");
_Static_assert(sizeof(sector_header_t) == 16 && sizeof(record_slot_t) == 272, "log format v1");
_Static_assert(sizeof(sector_header_t) + SLOTS_PER_SECTOR * sizeof(record_slot_t) == SECTOR_SIZE,
               "record slots fill one erase sector");

static const uint8_t sector_magic[] = {'P', '4', 'L', 'G'};
static const uint8_t record_magic[] = {'P', '4', 'L', 'R'};

static const esp_partition_t *partition;
static bool has_sector;
static size_t active_sector;
static uint32_t active_sequence;
static unsigned next_slot;

static size_t slot_offset(size_t sector, unsigned slot)
{
    return sector * SECTOR_SIZE + sizeof(sector_header_t) + slot * sizeof(record_slot_t);
}

static bool valid_sector(const sector_header_t *header)
{
    return memcmp(header->magic, sector_magic, sizeof(sector_magic)) == 0 && header->version == FORMAT_VERSION &&
           header->header_size == sizeof(*header) &&
           header->crc == esp_rom_crc32_le(0, (const uint8_t *)header, offsetof(sector_header_t, crc));
}

static bool is_newer(uint32_t a, uint32_t b)
{
    uint32_t distance = a - b;
    return distance != 0 && distance < UINT32_C(0x80000000);
}

static bool slot_touched(const record_slot_t *slot)
{
    const uint8_t *bytes = (const uint8_t *)slot;
    for (size_t i = 0; i < sizeof(*slot); ++i) {
        if (bytes[i] != 0xff) return true;
    }
    return false;
}

esp_err_t flash_log_store_init(void)
{
    if (partition) return ESP_OK;
    const esp_partition_t *p = esp_partition_find_first(ESP_PARTITION_TYPE_DATA,
                                                        (esp_partition_subtype_t)0x40, "p4logs");
    if (!p) return ESP_ERR_NOT_FOUND;
    if (p->encrypted || p->erase_size != SECTOR_SIZE) return ESP_ERR_NOT_SUPPORTED;
    if (p->size < 2 * SECTOR_SIZE || p->size % SECTOR_SIZE != 0) return ESP_ERR_INVALID_SIZE;

    has_sector = false;
    next_slot = 0;
    for (size_t sector = 0; sector < p->size / SECTOR_SIZE; ++sector) {
        sector_header_t header;
        esp_err_t err = esp_partition_read(p, sector * SECTOR_SIZE, &header, sizeof(header));
        if (err != ESP_OK) return err;
        if (valid_sector(&header) && (!has_sector || is_newer(header.sequence, active_sequence))) {
            has_sector = true;
            active_sector = sector;
            active_sequence = header.sequence;
        }
    }
    if (has_sector) {
        /* A torn write can leave any subset of a slot programmed. Check the
         * entire slot so the next boot never writes over those programmed bits. */
        record_slot_t record;
        for (unsigned slot = SLOTS_PER_SECTOR; slot > 0; --slot) {
            esp_err_t err = esp_partition_read(p, slot_offset(active_sector, slot - 1),
                                               &record, sizeof(record));
            if (err != ESP_OK) return err;
            if (slot_touched(&record)) {
                next_slot = slot;
                break;
            }
        }
    }
    partition = p;
    return ESP_OK;
}

static esp_err_t open_next_sector(void)
{
    const size_t count = partition->size / SECTOR_SIZE;
    const size_t sector = has_sector ? (active_sector + 1) % count : 0;
    sector_header_t header = {
        .version = FORMAT_VERSION, .header_size = sizeof(header),
        .sequence = has_sector ? active_sequence + UINT32_C(1) : 0,
    };
    memcpy(header.magic, sector_magic, sizeof(header.magic));
    header.crc = esp_rom_crc32_le(0, (const uint8_t *)&header, offsetof(sector_header_t, crc));

    /* The latest sector stays readable throughout erase and header programming. */
    esp_err_t err = esp_partition_erase_range(partition, sector * SECTOR_SIZE, SECTOR_SIZE);
    if (err != ESP_OK) return err;
    err = esp_partition_write(partition, sector * SECTOR_SIZE, &header, sizeof(header));
    if (err != ESP_OK) return err;
    active_sector = sector;
    active_sequence = header.sequence;
    has_sector = true;
    next_slot = 0;
    return ESP_OK;
}

esp_err_t flash_log_store_append(const void *data, size_t len)
{
    if (!data) return ESP_ERR_INVALID_ARG;
    if (!len || len > FLASH_LOG_STORE_MAX_RECORD) return ESP_ERR_INVALID_SIZE;
    esp_err_t err = flash_log_store_init();
    if (err != ESP_OK) return err;
    if (!has_sector || next_slot == SLOTS_PER_SECTOR) {
        err = open_next_sector();
    }
    if (err == ESP_OK) {
        record_slot_t record = {.length = (uint16_t)len};
        memcpy(record.magic, record_magic, sizeof(record.magic));
        memcpy(record.payload, data, len);
        uint32_t crc = esp_rom_crc32_le(0, (const uint8_t *)&record, offsetof(record_slot_t, crc));
        record.crc = esp_rom_crc32_le(crc, record.payload, (uint32_t)len);
        err = esp_partition_write(partition, slot_offset(active_sector, next_slot),
                                  &record, offsetof(record_slot_t, payload) + len);
    }
    if (err == ESP_OK) {
        ++next_slot;
    } else {
        /* A failed transfer may have programmed some bytes. Recover from the
         * on-flash headers and slots on the next call before writing again. */
        partition = NULL;
    }
    return err;
}
