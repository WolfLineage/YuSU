/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef YUSU_SIDECAR_BOOT_COMMON_H
#define YUSU_SIDECAR_BOOT_COMMON_H

#include <stddef.h>
#include <stdint.h>

#include "sidecar_abi.h"

static inline uint32_t sidecar_crc32c_update(uint32_t state, const void *data, size_t length) {
    const uint8_t *bytes = (const uint8_t *)data;
    uint32_t crc = state;
    for (size_t i = 0; i < length; i++) {
        crc ^= bytes[i];
        for (int bit = 0; bit < 8; bit++) {
            if (crc & 1u)
                crc = (crc >> 1) ^ 0x82f63b78u;
            else
                crc >>= 1;
        }
    }
    return crc;
}

static inline uint32_t sidecar_crc32c(const void *data, size_t length) {
    return ~sidecar_crc32c_update(~0u, data, length);
}

static inline uint32_t sidecar_checksum_skip(const void *base, size_t size, size_t skip_offset,
                                             size_t skip_length) {
    const uint8_t *bytes = (const uint8_t *)base;
    uint32_t state = ~0u;
    state = sidecar_crc32c_update(state, bytes, skip_offset);
    if (skip_offset + skip_length < size) {
        state = sidecar_crc32c_update(state, bytes + skip_offset + skip_length,
                                      size - skip_offset - skip_length);
    }
    return ~state;
}

static inline uint32_t sidecar_read_le32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

static inline uint64_t sidecar_read_le64(const uint8_t *p) {
    return (uint64_t)sidecar_read_le32(p) | ((uint64_t)sidecar_read_le32(p + 4) << 32);
}

static inline void sidecar_write_le32(uint8_t *p, uint32_t value) {
    p[0] = (uint8_t)value;
    p[1] = (uint8_t)(value >> 8);
    p[2] = (uint8_t)(value >> 16);
    p[3] = (uint8_t)(value >> 24);
}

static inline uint32_t sidecar_read_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) |
           (uint32_t)p[3];
}

static inline void sidecar_memset(void *dst, int value, size_t length) {
    uint8_t *bytes = (uint8_t *)dst;
    for (size_t i = 0; i < length; i++)
        bytes[i] = (uint8_t)value;
}

static inline void sidecar_memcpy(void *dst, const void *src, size_t length) {
    uint8_t *out = (uint8_t *)dst;
    const uint8_t *in = (const uint8_t *)src;
    // Fast path: both pointers 8-byte aligned, copy as uint64_t.
    if ((((uintptr_t)dst | (uintptr_t)src) & 7u) == 0u) {
        uint64_t *out64 = (uint64_t *)out;
        const uint64_t *in64 = (const uint64_t *)in;
        size_t words = length / 8u;
        for (size_t i = 0; i < words; i++)
            out64[i] = in64[i];
        size_t tail = length & 7u;
        out += words * 8u;
        in += words * 8u;
        for (size_t i = 0; i < tail; i++)
            out[i] = in[i];
        return;
    }
    for (size_t i = 0; i < length; i++)
        out[i] = in[i];
}

static inline void sidecar_memmove(void *dst, const void *src, size_t length) {
    uint8_t *out = (uint8_t *)dst;
    const uint8_t *in = (const uint8_t *)src;
    if (out <= in) {
        for (size_t i = 0; i < length; i++)
            out[i] = in[i];
    } else {
        for (size_t i = length; i > 0; i--)
            out[i - 1] = in[i - 1];
    }
}

static inline int sidecar_memcmp(const void *left, const void *right, size_t length) {
    const uint8_t *a = (const uint8_t *)left;
    const uint8_t *b = (const uint8_t *)right;
    for (size_t i = 0; i < length; i++) {
        if (a[i] != b[i])
            return a[i] < b[i] ? -1 : 1;
    }
    return 0;
}

static inline size_t sidecar_strlen(const char *text) {
    size_t length = 0;
    while (text[length] != '\0')
        length++;
    return length;
}

static inline int sidecar_strcmp(const char *left, const char *right) {
    while (*left && *left == *right) {
        left++;
        right++;
    }
    return (unsigned char)*left - (unsigned char)*right;
}

static inline int sidecar_strncmp(const char *left, const char *right, size_t n) {
    for (size_t i = 0; i < n; i++) {
        if (left[i] != right[i] || left[i] == '\0')
            return (unsigned char)left[i] - (unsigned char)right[i];
    }
    return 0;
}

static inline void sidecar_dcache_clean(const void *address, size_t length) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t start = (uint64_t)address & ~63ull;
    uint64_t end = ((uint64_t)address + length + 63ull) & ~63ull;
    for (uint64_t p = start; p < end; p += 64)
        __asm__ volatile("dc civac, %0" ::"r"(p) : "memory");
    __asm__ volatile("dsb sy" ::: "memory");
#else
    (void)address;
    (void)length;
#endif
}

static inline void sidecar_icache_sync(const void *address, size_t length) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t start = (uint64_t)address & ~63ull;
    uint64_t end = ((uint64_t)address + length + 63ull) & ~63ull;
    for (uint64_t p = start; p < end; p += 64)
        __asm__ volatile("dc civac, %0" ::"r"(p) : "memory");
    __asm__ volatile("dsb sy" ::: "memory");
    __asm__ volatile("ic ialluis" ::: "memory");
    __asm__ volatile("dsb ish" ::: "memory");
    __asm__ volatile("isb" ::: "memory");
#else
    (void)address;
    (void)length;
#endif
}

static inline int sidecar_arm64_image_valid(const void *blob, size_t length, uint64_t *image_size) {
    if (length < SIDECAR_ARM64_HEADER_SIZE)
        return 0;
    const uint8_t *bytes = (const uint8_t *)blob;
    if (sidecar_read_le32(bytes + 56) != SIDECAR_ARM64_IMAGE_MAGIC)
        return 0;
    uint64_t size = sidecar_read_le64(bytes + 16);
    if (size == 0 || size < length || size > SIDECAR_INNER_MAX_SIZE)
        return 0;
    if (image_size)
        *image_size = size;
    return 1;
}

static inline int sidecar_profile_valid(const struct sidecar_kernel_profile *profile) {
    if (profile->magic != SIDECAR_PROFILE_MAGIC || profile->version != SIDECAR_PROFILE_VERSION ||
        profile->size != SIDECAR_PROFILE_SIZE)
        return 0;
    return sidecar_checksum_skip(profile, sizeof(*profile), 96, 4) == profile->checksum;
}

static inline int sidecar_anchors_valid(const struct sidecar_kaslr_anchors *anchors) {
    if (anchors->magic != SIDECAR_ANCHORS_MAGIC || anchors->version != SIDECAR_ANCHORS_VERSION ||
        anchors->size != SIDECAR_ANCHORS_SIZE)
        return 0;
    return sidecar_checksum_skip(anchors, sizeof(*anchors), 88, 4) == anchors->checksum;
}

static inline int sidecar_manifest_valid(const struct sidecar_manifest *manifest) {
    if (manifest->magic != SIDECAR_MANIFEST_MAGIC ||
        manifest->version != SIDECAR_MANIFEST_VERSION ||
        manifest->size != SIDECAR_MANIFEST_SIZE)
        return 0;
    if (sidecar_checksum_skip(manifest, sizeof(*manifest), 496, 4) != manifest->checksum)
        return 0;
    if (!sidecar_profile_valid(&manifest->profile))
        return 0;
    if (!sidecar_anchors_valid(&manifest->anchors))
        return 0;
    if ((manifest->reserved_base & ((2u * 1024u * 1024u) - 1u)) != 0)
        return 0;
    if (manifest->reserved_size < SIDECAR_RESERVED_SIZE ||
        manifest->reserved_size > 6u * 1024u * 1024u)
        return 0;
    if (manifest->dtb_addr != manifest->reserved_base + SIDECAR_DTB_OFFSET)
        return 0;
    int key_nonzero = 0;
    for (size_t i = 0; i < sizeof(manifest->auth_key); i++)
        key_nonzero |= manifest->auth_key[i] != 0;
    return key_nonzero;
}

static inline void sidecar_trace_init(struct sidecar_boot_trace *trace) {
    sidecar_memset(trace, 0, sizeof(*trace));
    trace->magic = SIDECAR_BOOT_TRACE_MAGIC;
    trace->version = SIDECAR_BOOT_TRACE_VERSION;
}

static inline void sidecar_trace_log(struct sidecar_boot_trace *trace, uint32_t stage,
                                     int32_t status, uint64_t detail0, uint64_t detail1) {
    if (!trace || trace->magic != SIDECAR_BOOT_TRACE_MAGIC)
        return;
    uint32_t slot = trace->head % 120u;
    trace->entries[slot].stage = stage;
    trace->entries[slot].status = status;
    trace->entries[slot].detail0 = detail0;
    trace->entries[slot].detail1 = detail1;
    trace->entries[slot].aux = 0;
    trace->head++;
    if (status < 0) {
        trace->failed_stage = stage;
        trace->last_status = status;
    }
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    __asm__ volatile("dsb sy" ::: "memory");
#endif
}

#endif /* YUSU_SIDECAR_BOOT_COMMON_H */
