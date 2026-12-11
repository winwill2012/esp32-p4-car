#pragma once

#include <stddef.h>
#include "esp_err.h"

#ifdef __cplusplus
extern "C" {
#endif

#define FLASH_LOG_STORE_MAX_RECORD 256u

/* Call from the single log writer. Initialization is idempotent and read-only.
 * Append writes one complete record synchronously. It retries initialization
 * after a flash I/O error. No flush is needed once append returns ESP_OK.
 */
esp_err_t flash_log_store_init(void);
esp_err_t flash_log_store_append(const void *data, size_t len);

/* On-flash format v1 for offline export. All integers are little-endian.
 * Dedicated, unencrypted data/0x40 partition "p4logs"; sectors are 4096 B.
 * Sector header (16 B): "P4LG", u16 version=1, u16 header_size=16,
 *   u32 sequence, u32 CRC32 of bytes [0,12). Sequences start at zero and
 *   wrap modulo 2^32. Each new sector is the next physical sector in the ring.
 * Fifteen 272 B record slots start at sector offset 16. Slot header (16 B):
 *   "P4LR", u16 length (1..256), u16 zero, u32 CRC32 of bytes [0,8)
 *   concatenated with the exact payload, u32 zero. Payload starts at offset
 *   16. CRC32 is IEEE CRC-32 (as in zlib.crc32). The validated header and
 *   matching data CRC commit the record; erased/invalid slots are skipped.
 * Payloads are opaque bytes; concatenate them verbatim to restore the stream.
 * Read in sector sequence order, then slot order. A reboot resumes the newest
 * sector after its last touched slot and never rewrites a partially used slot.
 */

#ifdef __cplusplus
}
#endif
