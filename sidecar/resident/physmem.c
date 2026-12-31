/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"

uint64_t sidecar_linear_base(void) {
    return SIDECAR_LINEAR_BASE;
}

uint64_t sidecar_phys_read64(uint64_t pa) {
    uint64_t value = 0;
    if (sidecar_guarded_read64(pa, &value) != 0)
        return 0;
    return value;
}

uint32_t sidecar_phys_read32(uint64_t pa) {
    uint32_t value = 0;
    if (sidecar_guarded_read32(pa, &value) != 0)
        return 0;
    return value;
}

void sidecar_phys_write64(uint64_t pa, uint64_t value) {
    (void)sidecar_guarded_write64(pa, value);
}

void sidecar_phys_write32(uint64_t pa, uint32_t value) {
    (void)sidecar_guarded_write32(pa, value);
}

int sidecar_phys_read(uint64_t pa, void *dst, uint32_t length) {
    uint8_t *out = (uint8_t *)dst;
    for (uint32_t i = 0; i < length; i++) {
        uint8_t value = 0;
        if (sidecar_guarded_read8(pa + i, &value) != 0)
            return -1;
        out[i] = value;
    }
    return 0;
}

int sidecar_phys_write(uint64_t pa, const void *src, uint32_t length) {
    const uint8_t *in = (const uint8_t *)src;
    for (uint32_t i = 0; i < length; i++) {
        if (sidecar_guarded_write8(pa + i, in[i]) != 0)
            return -1;
    }
    return 0;
}
