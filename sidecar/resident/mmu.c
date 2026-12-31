/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"

#define PAGE_TABLE_ENTRIES 512u
#define PAGE_SIZE 0x1000ull
#define BLOCK_SIZE_2M 0x200000ull

#define DESC_VALID 1ull
#define DESC_TABLE 3ull
#define DESC_BLOCK 1ull
#define DESC_PAGE 3ull
#define DESC_PXN (1ull << 53)
#define DESC_UXN (1ull << 54)
#define DESC_AF (1ull << 10)
#define DESC_SH_INNER (3ull << 8)
#define DESC_ATTR_NORMAL 0ull
#define DESC_ATTR_DEVICE (1ull << 2)
#define DESC_AP_EL1_RO (1ull << 7)

#define BLOCK_NORMAL_RW_NX (DESC_ATTR_NORMAL | DESC_SH_INNER | DESC_AF | DESC_PXN | DESC_UXN | DESC_BLOCK)
#define BLOCK_DEVICE_NX (DESC_ATTR_DEVICE | DESC_AF | DESC_PXN | DESC_UXN | DESC_BLOCK)
#define PAGE_RO_X (DESC_ATTR_NORMAL | DESC_SH_INNER | DESC_AF | DESC_AP_EL1_RO | DESC_PAGE)
#define PAGE_RW_NX (DESC_ATTR_NORMAL | DESC_SH_INNER | DESC_AF | DESC_PXN | DESC_UXN | DESC_PAGE)

static uint64_t g_table_next;
static uint64_t g_table_end;
static uint64_t g_l0_pa;

static uint64_t *alloc_table(void) {
    if (g_table_next + PAGE_SIZE > g_table_end)
        return NULL;
    uint64_t *table = (uint64_t *)g_table_next;
    for (uint32_t i = 0; i < PAGE_TABLE_ENTRIES; i++)
        table[i] = 0;
    g_table_next += PAGE_SIZE;
    return table;
}

static uint64_t table_desc(uint64_t *table) {
    return ((uint64_t)table & ~0xfffull) | DESC_TABLE;
}

int sidecar_mmu_init(uint64_t page_tables_pa, uint64_t reserved_base, uint64_t inner_code_size,
                     const struct sidecar_mem_bank *banks, uint32_t bank_count,
                     uint64_t gicd, uint64_t gicd_size, uint64_t gicr, uint64_t gicr_size) {
    g_table_next = page_tables_pa;
    g_table_end = page_tables_pa + SIDECAR_PAGETABLES_SIZE;
    uint64_t *l0 = alloc_table();
    if (!l0)
        return -1;
    g_l0_pa = (uint64_t)l0;

    uint64_t *linear_l1 = alloc_table();
    if (!linear_l1)
        return -1;
    uint64_t linear_l0_index = (SIDECAR_LINEAR_BASE >> 39) & 0x1ffu;
    l0[linear_l0_index] = table_desc(linear_l1);
    uint64_t *linear_l2_cache[512];
    for (uint32_t i = 0; i < 512; i++)
        linear_l2_cache[i] = NULL;
    if (!banks || bank_count == 0)
        return -1;
    for (uint32_t bank = 0; bank < bank_count; bank++) {
        uint64_t base = banks[bank].base;
        uint64_t size = banks[bank].size;
        if (size == 0)
            continue;
        uint64_t end = base + size;
        if (end < base)
            return -1;
        uint64_t ram_start = base & ~(BLOCK_SIZE_2M - 1ull);
        uint64_t ram_end = (end + BLOCK_SIZE_2M - 1ull) & ~(BLOCK_SIZE_2M - 1ull);
        if (ram_end < end)
            return -1;
        for (uint64_t pa = ram_start; pa < ram_end; pa += BLOCK_SIZE_2M) {
            uint64_t va = SIDECAR_LINEAR_BASE + pa;
            uint64_t l1_index = (va >> 30) & 0x1ffu;
            if (!linear_l2_cache[l1_index]) {
                uint64_t *l2 = alloc_table();
                if (!l2)
                    return -1;
                linear_l2_cache[l1_index] = l2;
                linear_l1[l1_index] = table_desc(l2);
            }
            linear_l2_cache[l1_index][(va >> 21) & 0x1ffu] = pa | BLOCK_NORMAL_RW_NX;
        }
    }

    uint64_t *ident_l1 = alloc_table();
    if (!ident_l1)
        return -1;
    l0[0] = table_desc(ident_l1);
    uint64_t *ident_l2_cache[512];
    for (uint32_t i = 0; i < 512; i++)
        ident_l2_cache[i] = NULL;
    uint64_t reserved_l1_index = (reserved_base >> 30) & 0x1ffu;
    uint64_t *reserved_l2 = alloc_table();
    if (!reserved_l2)
        return -1;
    ident_l2_cache[reserved_l1_index] = reserved_l2;
    ident_l1[reserved_l1_index] = table_desc(reserved_l2);

    uint64_t *reserved_l3 = alloc_table();
    if (!reserved_l3)
        return -1;
    uint64_t reserved_l2_index = (reserved_base >> 21) & 0x1ffu;
    reserved_l2[reserved_l2_index] = table_desc(reserved_l3);
    uint64_t page_base = reserved_base & ~(BLOCK_SIZE_2M - 1ull);
    for (uint32_t page = 0; page < 512; page++) {
        uint64_t pa = page_base + (uint64_t)page * PAGE_SIZE;
        uint64_t offset = pa - reserved_base;
        uint64_t desc = offset < inner_code_size ? PAGE_RO_X : PAGE_RW_NX;
        reserved_l3[page] = pa | desc;
    }
    for (uint64_t pa = reserved_base + BLOCK_SIZE_2M; pa < reserved_base + SIDECAR_RESERVED_SIZE;
         pa += BLOCK_SIZE_2M) {
        uint64_t l1_index = (pa >> 30) & 0x1ffu;
        if (!ident_l2_cache[l1_index]) {
            uint64_t *l2 = alloc_table();
            if (!l2)
                return -1;
            ident_l2_cache[l1_index] = l2;
            ident_l1[l1_index] = table_desc(l2);
        }
        ident_l2_cache[l1_index][(pa >> 21) & 0x1ffu] = pa | BLOCK_NORMAL_RW_NX;
    }

    const uint64_t device_bases[2] = {gicd, gicr};
    const uint64_t device_sizes[2] = {gicd_size, gicr_size};
    for (int region = 0; region < 2; region++) {
        if (device_bases[region] == 0 || device_sizes[region] == 0)
            continue;
        uint64_t start = device_bases[region] & ~(BLOCK_SIZE_2M - 1ull);
        uint64_t end = (device_bases[region] + device_sizes[region] + BLOCK_SIZE_2M - 1ull) &
                       ~(BLOCK_SIZE_2M - 1ull);
        for (uint64_t pa = start; pa < end; pa += BLOCK_SIZE_2M) {
            uint64_t l1_index = (pa >> 30) & 0x1ffu;
            if (!ident_l2_cache[l1_index]) {
                uint64_t *l2 = alloc_table();
                if (!l2)
                    return -1;
                ident_l2_cache[l1_index] = l2;
                ident_l1[l1_index] = table_desc(l2);
            }
            ident_l2_cache[l1_index][(pa >> 21) & 0x1ffu] = pa | BLOCK_DEVICE_NX;
        }
    }
    return 0;
}

void sidecar_mmu_enable(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t mair = 0xffull;
    uint64_t mmfr = 0;
    __asm__ volatile("mrs %0, id_aa64mmfr0_el1" : "=r"(mmfr));
    uint64_t ips = mmfr & 0xfull;
    if (ips > 5ull)
        ips = 5ull;
    if (ips < 2ull)
        ips = 2ull;
    uint64_t tcr = 16ull | (1ull << 8) | (1ull << 10) | (3ull << 12) | (1ull << 23) | (ips << 32);
    __asm__ volatile("msr mair_el1, %0" ::"r"(mair));
    __asm__ volatile("msr tcr_el1, %0" ::"r"(tcr));
    __asm__ volatile("msr ttbr0_el1, %0" ::"r"(g_l0_pa));
    __asm__ volatile("msr ttbr1_el1, %0" ::"r"(0ull));
    __asm__ volatile("dsb ish\nisb" ::: "memory");
    __asm__ volatile("tlbi vmalle1\ndsb ish\nisb" ::: "memory");
    uint64_t sctlr = 0;
    __asm__ volatile("mrs %0, sctlr_el1" : "=r"(sctlr));
    sctlr &= ~((1ull << 1) | (1ull << 25) | (1ull << 24)); /* A, EE, E0E */
    sctlr |= (1ull << 0) | (1ull << 2) | (1ull << 12) | (1ull << 19);
    __asm__ volatile("msr sctlr_el1, %0\nisb" ::"r"(sctlr) : "memory");
#endif
}
