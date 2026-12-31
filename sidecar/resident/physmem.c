/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"

static inline volatile uint8_t *sidecar_linear_ptr(uint64_t pa) {
    return (volatile uint8_t *)(SIDECAR_LINEAR_BASE + pa);
}

uint64_t sidecar_linear_base(void) {
    return SIDECAR_LINEAR_BASE;
}

uint64_t sidecar_phys_read64(uint64_t pa) {
    volatile uint8_t *ptr = sidecar_linear_ptr(pa);
    uint64_t value = 0;
    for (int i = 7; i >= 0; i--)
        value = (value << 8) | ptr[i];
    __asm__ volatile("dmb ishld" ::: "memory");
    return value;
}

uint32_t sidecar_phys_read32(uint64_t pa) {
    volatile uint8_t *ptr = sidecar_linear_ptr(pa);
    uint32_t value = (uint32_t)ptr[0] | ((uint32_t)ptr[1] << 8) | ((uint32_t)ptr[2] << 16) |
                     ((uint32_t)ptr[3] << 24);
    __asm__ volatile("dmb ishld" ::: "memory");
    return value;
}

void sidecar_phys_write64(uint64_t pa, uint64_t value) {
    volatile uint8_t *ptr = sidecar_linear_ptr(pa);
    for (int i = 0; i < 8; i++)
        ptr[i] = (uint8_t)(value >> (i * 8));
    __asm__ volatile("dsb ishst" ::: "memory");
}

void sidecar_phys_write32(uint64_t pa, uint32_t value) {
    volatile uint8_t *ptr = sidecar_linear_ptr(pa);
    for (int i = 0; i < 4; i++)
        ptr[i] = (uint8_t)(value >> (i * 8));
    __asm__ volatile("dsb ishst" ::: "memory");
}

int sidecar_phys_read(uint64_t pa, void *dst, uint32_t length) {
    volatile uint8_t *src = sidecar_linear_ptr(pa);
    uint8_t *out = (uint8_t *)dst;
    for (uint32_t i = 0; i < length; i++)
        out[i] = src[i];
    __asm__ volatile("dmb ishld" ::: "memory");
    return 0;
}

int sidecar_phys_write(uint64_t pa, const void *src, uint32_t length) {
    volatile uint8_t *dst = sidecar_linear_ptr(pa);
    const uint8_t *in = (const uint8_t *)src;
    for (uint32_t i = 0; i < length; i++)
        dst[i] = in[i];
    __asm__ volatile("dsb ishst" ::: "memory");
    return 0;
}
