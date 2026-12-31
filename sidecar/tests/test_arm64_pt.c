/* SPDX-License-Identifier: GPL-2.0-only */
#include <stdio.h>

#include "mock_physmem.h"
#include "resident.h"

#define CHECK(condition)                                                                           \
    do {                                                                                           \
        if (!(condition)) {                                                                        \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition);                   \
            return 1;                                                                              \
        }                                                                                          \
    } while (0)

int main(void) {
    mock_phys_reset();
    uint64_t l0 = 0x80000000ull;
    uint64_t l1 = 0x80001000ull;
    uint64_t l2 = 0x80002000ull;
    uint64_t l3 = 0x80003000ull;
    sidecar_phys_write64(l0 + 0 * 8, l1 | 3ull);
    sidecar_phys_write64(l1 + 0 * 8, l2 | 3ull);
    sidecar_phys_write64(l2 + 0 * 8, 0x80000000ull | 1ull); /* 2 MiB block */
    sidecar_phys_write64(l2 + 1 * 8, l3 | 3ull);
    sidecar_phys_write64(l3 + 5 * 8, 0x80005000ull | 3ull);
    sidecar_phys_write64(l1 + 1 * 8, 0x80000000ull | 1ull); /* 1 GiB block */

    uint64_t pa = 0;
    CHECK(sidecar_arm64_pt_translate(l0, 0x00123456ull, 48, &pa) == 0);
    CHECK(pa == 0x80123456ull);
    CHECK(sidecar_arm64_pt_translate(l0, 0x00205123ull, 48, &pa) == 0);
    CHECK(pa == 0x80005123ull);
    CHECK(sidecar_arm64_pt_translate(l0, 0x40012345ull, 48, &pa) == 0);
    CHECK(pa == 0x80012345ull);
    CHECK(sidecar_arm64_pt_translate(l0, 0x00400000ull, 48, &pa) != 0);

    uint64_t three_l0 = 0x80004000ull;
    uint64_t three_l1 = 0x80005000ull;
    sidecar_phys_write64(three_l0 + 0 * 8, three_l1 | 3ull);
    sidecar_phys_write64(three_l1 + 1 * 8, 0x80000000ull | 1ull);
    CHECK(sidecar_arm64_pt_translate(three_l0, 0x00201234ull, 39, &pa) == 0);
    CHECK(pa == 0x80001234ull);
    CHECK(sidecar_arm64_pt_translate(three_l0, 0x00000000ull, 39, &pa) != 0);
    CHECK(sidecar_arm64_pt_translate(l0, 0x00123456ull, 12, &pa) != 0);

    printf("test_arm64_pt: ok\n");
    return 0;
}
