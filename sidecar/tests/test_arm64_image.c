/* SPDX-License-Identifier: GPL-2.0-only */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "boot_common.h"

#define CHECK(condition)                                                                           \
    do {                                                                                           \
        if (!(condition)) {                                                                        \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition);                   \
            return 1;                                                                              \
        }                                                                                          \
    } while (0)

#ifndef SIDECAR_INNER_BIN_PATH
#define SIDECAR_INNER_BIN_PATH "build/sidecar_inner.bin"
#endif

static void put_le32(uint8_t *out, uint32_t value) {
    for (int i = 0; i < 4; i++)
        out[i] = (uint8_t)(value >> (i * 8));
}

static void put_le64(uint8_t *out, uint64_t value) {
    for (int i = 0; i < 8; i++)
        out[i] = (uint8_t)(value >> (i * 8));
}

int main(void) {
    uint8_t header[SIDECAR_ARM64_HEADER_SIZE];
    memset(header, 0, sizeof(header));
    put_le64(header + 16, 0x100000ull);
    put_le32(header + 56, SIDECAR_ARM64_IMAGE_MAGIC);
    uint64_t image_size = 0;
    /* A 64-byte header declares image_size 0x100000 and is valid. */
    CHECK(sidecar_arm64_image_valid(header, sizeof(header), &image_size) == 1);
    CHECK(image_size == 0x100000ull);

    put_le32(header + 56, 0x12345678u);
    CHECK(sidecar_arm64_image_valid(header, sizeof(header), &image_size) == 0);
    put_le32(header + 56, SIDECAR_ARM64_IMAGE_MAGIC);

    put_le64(header + 16, SIDECAR_INNER_MAX_SIZE + 1ull);
    CHECK(sidecar_arm64_image_valid(header, sizeof(header), &image_size) == 0);
    put_le64(header + 16, SIDECAR_INNER_MAX_SIZE);
    CHECK(sidecar_arm64_image_valid(header, sizeof(header), &image_size) == 1);

    FILE *file = fopen(SIDECAR_INNER_BIN_PATH, "rb");
    CHECK(file != NULL);
    CHECK(fseek(file, 0, SEEK_END) == 0);
    long length = ftell(file);
    CHECK(length > 0);
    CHECK(fseek(file, 0, SEEK_SET) == 0);
    uint8_t *blob = (uint8_t *)malloc((size_t)length);
    CHECK(blob != NULL);
    CHECK(fread(blob, 1, (size_t)length, file) == (size_t)length);
    fclose(file);
    image_size = 0;
    CHECK(sidecar_arm64_image_valid(blob, (size_t)length, &image_size) == 1);
    CHECK(image_size == SIDECAR_INNER_HEADER_IMAGE_SIZE);
    CHECK(sidecar_read_le32(blob + 56) == SIDECAR_ARM64_IMAGE_MAGIC);
    free(blob);
    printf("test_arm64_image: ok\n");
    return 0;
}
