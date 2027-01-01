/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"

#define ARM64_PTE_VALID 1ull
#define ARM64_PTE_TABLE_OR_PAGE 3ull
#define ARM64_PTE_BLOCK 1ull
#define ARM64_PTE_ADDR_MASK 0x0000fffffffff000ull

int sidecar_arm64_pt_translate(uint64_t table_pa, uint64_t va, uint32_t va_bits,
                               uint64_t *pa_out) {
    if (!pa_out || va_bits < 32 || va_bits > 48)
        return -1;
    int levels = va_bits > 39 ? 4 : 3;
    if (va_bits == 42)
        levels = 4;
    uint64_t table = table_pa & ARM64_PTE_ADDR_MASK;
    for (int level = levels - 1; level >= 0; level--) {
        uint32_t shift = 12u + (uint32_t)level * 9u;
        uint64_t index = (va >> shift) & 0x1ffu;
        uint64_t entry = sidecar_phys_read64(table + index * 8u);
        uint64_t type = entry & 3ull;
        if (type == 0)
            return -1;
        if (type == ARM64_PTE_TABLE_OR_PAGE) {
            if (level == 0) {
                uint64_t pa = (entry & ARM64_PTE_ADDR_MASK) | (va & 0xfffu);
                *pa_out = pa;
                return 0;
            }
            table = entry & ARM64_PTE_ADDR_MASK;
            continue;
        }
        if (type == ARM64_PTE_BLOCK) {
            if (level == 2) {
                uint64_t mask = (1ull << 30) - 1ull;
                *pa_out = (entry & ~mask & ARM64_PTE_ADDR_MASK) | (va & mask);
                return 0;
            }
            if (level == 1) {
                uint64_t mask = (1ull << 21) - 1ull;
                *pa_out = (entry & ~mask & ARM64_PTE_ADDR_MASK) | (va & mask);
                return 0;
            }
            return -1;
        }
        return -1;
    }
    return -1;
}
