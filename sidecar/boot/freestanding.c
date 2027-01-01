/* SPDX-License-Identifier: GPL-2.0-only */
/* Minimal freestanding memory primitives for the sidecar firmware. */
#include <stddef.h>
#include <stdint.h>

void *memset(void *dst, int value, size_t length) {
    uint8_t *bytes = (uint8_t *)dst;
    for (size_t i = 0; i < length; i++)
        bytes[i] = (uint8_t)value;
    return dst;
}

void *memcpy(void *dst, const void *src, size_t length) {
    uint8_t *out = (uint8_t *)dst;
    const uint8_t *in = (const uint8_t *)src;
    for (size_t i = 0; i < length; i++)
        out[i] = in[i];
    return dst;
}

void *memmove(void *dst, const void *src, size_t length) {
    uint8_t *out = (uint8_t *)dst;
    const uint8_t *in = (const uint8_t *)src;
    if (out <= in) {
        for (size_t i = 0; i < length; i++)
            out[i] = in[i];
    } else {
        for (size_t i = length; i > 0; i--)
            out[i - 1] = in[i - 1];
    }
    return dst;
}

int memcmp(const void *left, const void *right, size_t length) {
    const uint8_t *a = (const uint8_t *)left;
    const uint8_t *b = (const uint8_t *)right;
    for (size_t i = 0; i < length; i++) {
        if (a[i] != b[i])
            return a[i] < b[i] ? -1 : 1;
    }
    return 0;
}
