/* SPDX-License-Identifier: GPL-2.0-only */
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "fdt.h"

#define CHECK(condition)                                                                           \
    do {                                                                                           \
        if (!(condition)) {                                                                        \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition);                   \
            return 1;                                                                              \
        }                                                                                          \
    } while (0)

static uint8_t g_struct[4096];
static uint32_t g_struct_len;
static uint8_t g_strings[1024];
static uint32_t g_strings_len = 1;

static void put_be32(uint8_t *out, uint32_t value) {
    out[0] = (uint8_t)(value >> 24);
    out[1] = (uint8_t)(value >> 16);
    out[2] = (uint8_t)(value >> 8);
    out[3] = (uint8_t)value;
}

static uint32_t add_string(const char *text) {
    uint32_t offset = g_strings_len;
    uint32_t length = (uint32_t)strlen(text) + 1u;
    memcpy(g_strings + g_strings_len, text, length);
    g_strings_len += length;
    return offset;
}

static void emit_u32(uint32_t value) {
    put_be32(g_struct + g_struct_len, value);
    g_struct_len += 4;
}

static void emit_pad(void) {
    while (g_struct_len & 3u)
        g_struct[g_struct_len++] = 0;
}

static void emit_node(const char *name) {
    emit_u32(FDT_BEGIN_NODE);
    uint32_t length = (uint32_t)strlen(name) + 1u;
    memcpy(g_struct + g_struct_len, name, length);
    g_struct_len += length;
    emit_pad();
}

static void emit_end_node(void) {
    emit_u32(FDT_END_NODE);
}

static void emit_prop(const char *name, const void *value, uint32_t length) {
    emit_u32(FDT_PROP);
    emit_u32(length);
    emit_u32(add_string(name));
    memcpy(g_struct + g_struct_len, value, length);
    g_struct_len += length;
    emit_pad();
}

static void emit_prop_u32(const char *name, uint32_t value) {
    uint8_t bytes[4];
    put_be32(bytes, value);
    emit_prop(name, bytes, 4);
}

static uint32_t build_fdt(uint8_t *out, uint32_t capacity) {
    memset(g_struct, 0, sizeof(g_struct));
    memset(g_strings, 0, sizeof(g_strings));
    g_struct_len = 0;
    g_strings_len = 1;

    emit_node("");
    emit_prop_u32("#address-cells", 2);
    emit_prop_u32("#size-cells", 2);

    emit_node("cpus");
    emit_prop_u32("#address-cells", 1);
    emit_prop_u32("#size-cells", 0);
    for (uint32_t cpu = 0; cpu < 3; cpu++) {
        char name[16];
        name[0] = 'c';
        name[1] = 'p';
        name[2] = 'u';
        name[3] = '@';
        name[4] = (char)('0' + cpu);
        name[5] = '\0';
        emit_node(name);
        emit_prop_u32("reg", cpu);
        emit_prop("status", "okay", 5);
        uint32_t capacity_value = cpu == 0 ? 1024u : (cpu == 1 ? 512u : 768u);
        emit_prop_u32("capacity-dmips-mhz", capacity_value);
        emit_end_node();
    }
    emit_end_node();

    emit_node("psci");
    emit_prop("method", "smc", 4);
    emit_prop_u32("cpu_on", 0xc4000003u);
    emit_end_node();

    emit_node("memory@80000000");
    {
        uint8_t reg[16];
        put_be32(reg + 0, 0);
        put_be32(reg + 4, 0x80000000u);
        put_be32(reg + 8, 0);
        put_be32(reg + 12, 0x80000000u);
        emit_prop("reg", reg, sizeof(reg));
    }
    emit_end_node();

    emit_node("interrupt-controller@10000000");
    emit_prop("compatible", "arm,gic-v3", 12);
    {
        uint8_t reg[32];
        put_be32(reg + 0, 0);
        put_be32(reg + 4, 0x10000000u);
        put_be32(reg + 8, 0);
        put_be32(reg + 12, 0x10000u);
        put_be32(reg + 16, 0);
        put_be32(reg + 20, 0x10040000u);
        put_be32(reg + 24, 0);
        put_be32(reg + 28, 0x200000u);
        emit_prop("reg", reg, sizeof(reg));
    }
    emit_end_node();

    emit_end_node();
    emit_u32(FDT_END);

    uint32_t off_rsv = 40;
    uint32_t off_struct = 56;
    uint32_t off_strings = off_struct + g_struct_len;
    uint32_t total = off_strings + g_strings_len;
    if (total > capacity)
        return 0;
    memset(out, 0, total);
    put_be32(out + 0, FDT_MAGIC);
    put_be32(out + 4, total);
    put_be32(out + 8, off_struct);
    put_be32(out + 12, off_strings);
    put_be32(out + 16, off_rsv);
    put_be32(out + 20, 17);
    put_be32(out + 24, 16);
    put_be32(out + 28, 0);
    put_be32(out + 32, g_strings_len);
    put_be32(out + 36, g_struct_len);
    memcpy(out + off_struct, g_struct, g_struct_len);
    memcpy(out + off_strings, g_strings, g_strings_len);
    return total;
}

int main(void) {
    static uint8_t blob[4096];
    uint32_t total = build_fdt(blob, sizeof(blob));
    CHECK(total > 0);
    uint32_t parsed_total = 0;
    CHECK(sidecar_fdt_validate(blob, sizeof(blob), &parsed_total) == 0);
    CHECK(parsed_total == total);

    struct sidecar_fdt_summary summary;
    CHECK(sidecar_fdt_summarize(blob, sizeof(blob), &summary) == 0);
    CHECK(summary.cpu_count == 3);
    CHECK(summary.has_memory && summary.memory_base == 0x80000000ull);
    CHECK(summary.memory_size == 0x80000000ull);
    CHECK(summary.has_gic && summary.gicd_base == 0x10000000ull);
    CHECK(summary.gicr_base == 0x10040000ull);
    CHECK(summary.psci_found && summary.psci_use_hvc == 0);
    CHECK(summary.psci_cpu_on == 0xc4000003u);

    struct sidecar_fdt_cpu chosen;
    CHECK(sidecar_fdt_pick_side_core(blob, sizeof(blob), &chosen) == 0);
    CHECK(chosen.reg == 1);
    CHECK(chosen.capacity == 512);
    CHECK(sidecar_fdt_mark_status_fail(blob, sizeof(blob), &chosen) == 0);
    CHECK(memcmp(blob + chosen.status_offset, "fail", 5) == 0);

    struct sidecar_psci_info psci;
    CHECK(sidecar_fdt_parse_psci(blob, sizeof(blob), &psci) == 0);
    CHECK(psci.use_hvc == 0 && psci.cpu_on_id == 0xc4000003u);
    uint64_t base = 0, size = 0;
    CHECK(sidecar_fdt_find_memory(blob, sizeof(blob), &base, &size) == 0);
    CHECK(base == 0x80000000ull && size == 0x80000000ull);
    uint64_t gicd = 0, gicr = 0;
    CHECK(sidecar_fdt_find_gic(blob, sizeof(blob), &gicd, NULL, &gicr, NULL) == 0);
    CHECK(gicd == 0x10000000ull && gicr == 0x10040000ull);

    uint32_t before = parsed_total;
    CHECK(sidecar_fdt_add_memreserve(blob, sizeof(blob), 0x90000000ull, 0x400000ull) == 0);
    CHECK(sidecar_fdt_add_memreserve(blob, sizeof(blob), 0x92000000ull, 0x200000ull) == 0);
    CHECK(sidecar_fdt_validate(blob, sizeof(blob), &parsed_total) == 0);
    CHECK(parsed_total == before + 32u);
    uint64_t entry_addr = fdt_read_be64(blob + 40);
    uint64_t entry_size = fdt_read_be64(blob + 48);
    CHECK(entry_addr == 0x90000000ull && entry_size == 0x400000ull);
    CHECK(fdt_read_be64(blob + 56) == 0x92000000ull);
    CHECK(fdt_read_be64(blob + 64) == 0x200000ull);
    CHECK(fdt_read_be64(blob + 72) == 0 && fdt_read_be64(blob + 80) == 0);
    CHECK(sidecar_fdt_summarize(blob, sizeof(blob), &summary) == 0);
    CHECK(summary.cpu_count == 3);
    CHECK(sidecar_fdt_pick_side_core(blob, sizeof(blob), &chosen) == 0);
    CHECK(chosen.reg == 1);

    printf("test_fdt: ok\n");
    return 0;
}
