/* SPDX-License-Identifier: GPL-2.0-only */
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

#include "boot_common.h"
#include "sidecar_abi.h"

#define CHECK(condition)                                                                           \
    do {                                                                                           \
        if (!(condition)) {                                                                        \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition);                   \
            return 1;                                                                              \
        }                                                                                          \
    } while (0)

int main(void) {
    CHECK(sizeof(struct sidecar_kernel_profile) == 256u);
    CHECK(sizeof(struct sidecar_kaslr_anchors) == 128u);
    CHECK(sizeof(struct sidecar_manifest) == 512u);
    CHECK(sizeof(struct sidecar_boot_trace) == 4096u);
    CHECK(sizeof(struct sidecar_sa_mailbox) == 4096u);
    CHECK(sizeof(struct sidecar_sa_request) == 88u);
    CHECK(sizeof(struct sidecar_sa_response) == 32u);
    CHECK(sizeof(struct sidecar_outer_meta) == 32u);
    CHECK(sizeof(struct sidecar_runtime) == 912u);
    CHECK(offsetof(struct sidecar_runtime, manifest) == 400u);
    CHECK(offsetof(struct sidecar_kaslr_anchors, va_bits) == 72u);
    CHECK(offsetof(struct sidecar_kernel_profile, checksum) == 96u);
    CHECK(offsetof(struct sidecar_kaslr_anchors, checksum) == 88u);
    CHECK(offsetof(struct sidecar_manifest, profile) == 80u);
    CHECK(offsetof(struct sidecar_manifest, anchors) == 336u);
    CHECK(offsetof(struct sidecar_manifest, auth_key) == 464u);
    CHECK(offsetof(struct sidecar_manifest, checksum) == 496u);
    CHECK(offsetof(struct sidecar_sa_mailbox, data) == 136u);
    CHECK(sidecar_crc32c("123456789", 9) == 0xe3069283u);
    CHECK(SIDECAR_SA_DATA_MAX == 3960u);
    printf("test_abi_layout: ok\n");
    return 0;
}
