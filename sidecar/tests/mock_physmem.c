/* SPDX-License-Identifier: GPL-2.0-only */
#include "mock_physmem.h"
#include "resident.h"

static uint8_t mock_low[MOCK_WINDOW_SIZE];
static uint8_t mock_high[MOCK_WINDOW_SIZE];

void mock_phys_reset(void) {
    for (uint32_t i = 0; i < MOCK_WINDOW_SIZE; i++) {
        mock_low[i] = 0;
        mock_high[i] = 0;
    }
}

static volatile uint8_t *mock_ptr(uint64_t pa, uint32_t length) {
    if (pa >= MOCK_LOW_BASE && pa - MOCK_LOW_BASE + length <= MOCK_WINDOW_SIZE)
        return &mock_low[pa - MOCK_LOW_BASE];
    if (pa >= MOCK_HIGH_BASE && pa - MOCK_HIGH_BASE + length <= MOCK_WINDOW_SIZE)
        return &mock_high[pa - MOCK_HIGH_BASE];
    return (volatile uint8_t *)0;
}

uint64_t sidecar_linear_base(void) {
    return SIDECAR_LINEAR_BASE;
}

uint64_t sidecar_phys_read64(uint64_t pa) {
    volatile uint8_t *ptr = mock_ptr(pa, 8);
    if (!ptr)
        return 0;
    uint64_t value = 0;
    for (int i = 7; i >= 0; i--)
        value = (value << 8) | ptr[i];
    return value;
}

uint32_t sidecar_phys_read32(uint64_t pa) {
    volatile uint8_t *ptr = mock_ptr(pa, 4);
    if (!ptr)
        return 0;
    return (uint32_t)ptr[0] | ((uint32_t)ptr[1] << 8) | ((uint32_t)ptr[2] << 16) |
           ((uint32_t)ptr[3] << 24);
}

void sidecar_phys_write64(uint64_t pa, uint64_t value) {
    volatile uint8_t *ptr = mock_ptr(pa, 8);
    if (!ptr)
        return;
    for (int i = 0; i < 8; i++)
        ptr[i] = (uint8_t)(value >> (i * 8));
}

void sidecar_phys_write32(uint64_t pa, uint32_t value) {
    volatile uint8_t *ptr = mock_ptr(pa, 4);
    if (!ptr)
        return;
    for (int i = 0; i < 4; i++)
        ptr[i] = (uint8_t)(value >> (i * 8));
}

int sidecar_phys_read(uint64_t pa, void *dst, uint32_t length) {
    volatile uint8_t *ptr = mock_ptr(pa, length);
    if (!ptr)
        return -1;
    uint8_t *out = (uint8_t *)dst;
    for (uint32_t i = 0; i < length; i++)
        out[i] = ptr[i];
    return 0;
}

int sidecar_phys_write(uint64_t pa, const void *src, uint32_t length) {
    volatile uint8_t *ptr = mock_ptr(pa, length);
    if (!ptr)
        return -1;
    const uint8_t *in = (const uint8_t *)src;
    for (uint32_t i = 0; i < length; i++)
        ptr[i] = in[i];
    return 0;
}

int sidecar_guarded_write32(uint64_t pa, uint32_t value) {
    volatile uint8_t *ptr = mock_ptr(pa, 4);
    if (!ptr)
        return -1;
    for (int i = 0; i < 4; i++)
        ptr[i] = (uint8_t)(value >> (i * 8));
    return 0;
}

int sidecar_guarded_write64(uint64_t pa, uint64_t value) {
    volatile uint8_t *ptr = mock_ptr(pa, 8);
    if (!ptr)
        return -1;
    for (int i = 0; i < 8; i++)
        ptr[i] = (uint8_t)(value >> (i * 8));
    return 0;
}
