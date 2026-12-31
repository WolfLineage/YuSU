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
    emit_prop_u32("#address-cells", 2);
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
        uint8_t reg[8];
        put_be32(reg + 0, 0);
        put_be32(reg + 4, cpu == 0 ? 0x0u : (cpu == 1 ? 0x100u : 0x10100u));
        emit_prop("reg", reg, sizeof(reg));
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


static void put_be64(uint8_t *out, uint64_t value) {
    put_be32(out, (uint32_t)(value >> 32));
    put_be32(out + 4, (uint32_t)value);
}

static void emit_prop_u64(const char *name, uint64_t value) {
    uint8_t bytes[8];
    put_be64(bytes, value);
    emit_prop(name, bytes, 8);
}

static uint32_t build_fdt_v2(uint8_t *out, uint32_t capacity) {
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
        snprintf(name, sizeof(name), "cpu@%u", cpu);
        emit_node(name);
        emit_prop_u32("reg", cpu);
        if (cpu != 1)
            emit_prop("status", "okay", 5);
        uint32_t capacity_value = cpu == 0 ? 1024u : (cpu == 1 ? 512u : 768u);
        emit_prop_u32("capacity-dmips-mhz", capacity_value);
        emit_end_node();
    }
    emit_node("cpu-map");
    emit_end_node();
    emit_end_node();

    emit_node("psci");
    emit_prop("compatible", "arm,psci-1.0", 14);
    emit_prop("method", "hvc", 4);
    emit_end_node();

    emit_node("memory@80000000");
    {
        uint8_t reg[32];
        put_be32(reg + 0, 0);
        put_be32(reg + 4, 0x80000000u);
        put_be32(reg + 8, 0);
        put_be32(reg + 12, 0x40000000u);
        put_be32(reg + 16, 0);
        put_be32(reg + 20, 0xa0000000u);
        put_be32(reg + 24, 0);
        put_be32(reg + 28, 0x20000000u);
        emit_prop("reg", reg, sizeof(reg));
    }
    emit_end_node();

    emit_node("soc");
    emit_prop_u32("#address-cells", 2);
    emit_prop_u32("#size-cells", 2);
    emit_prop("compatible", "simple-bus", 11);
    {
        uint8_t ranges[24];
        put_be64(ranges + 0, 0x0ull);
        put_be64(ranges + 8, 0x10000000ull);
        put_be64(ranges + 16, 0x40000000ull);
        emit_prop("ranges", ranges, sizeof(ranges));
    }
    emit_node("interrupt-controller@dead");
    emit_prop("compatible", "vendor,not-gic", 14);
    {
        uint8_t bogus_reg[32];
        memset(bogus_reg, 0x7f, sizeof(bogus_reg));
        emit_prop("reg", bogus_reg, sizeof(bogus_reg));
    }
    emit_end_node();
    emit_node("interrupt-controller@0");
    emit_prop("compatible", "vendor,bus\0arm,gic-v3", 22);
    {
        uint8_t reg[32];
        put_be32(reg + 0, 0);
        put_be32(reg + 4, 0x00000000u);
        put_be32(reg + 8, 0);
        put_be32(reg + 12, 0x10000u);
        put_be32(reg + 16, 0);
        put_be32(reg + 20, 0x00040000u);
        put_be32(reg + 24, 0);
        put_be32(reg + 28, 0x200000u);
        emit_prop("reg", reg, sizeof(reg));
    }
    emit_end_node();
    emit_end_node();

    emit_node("chosen");
    emit_prop_u64("linux,initrd-start", 0x88000000ull);
    emit_prop_u64("linux,initrd-end", 0x88800000ull);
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

static uint32_t finish_generated_fdt(uint8_t *out, uint32_t capacity) {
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

static uint32_t build_fdt_ok_status(uint8_t *out, uint32_t capacity) {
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
        snprintf(name, sizeof(name), "cpu@%u", cpu);
        emit_node(name);
        emit_prop_u32("reg", cpu);
        if (cpu == 1)
            emit_prop("status", "ok", 3);
        else
            emit_prop("status", "okay", 5);
        emit_prop_u32("capacity-dmips-mhz", cpu == 0 ? 1024u : (cpu == 1 ? 512u : 768u));
        emit_end_node();
    }
    emit_end_node();
    emit_end_node();
    return finish_generated_fdt(out, capacity);
}

static uint32_t build_fdt_without_status_string(uint8_t *out, uint32_t capacity) {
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
    for (uint32_t cpu = 0; cpu < 2; cpu++) {
        char name[16];
        snprintf(name, sizeof(name), "cpu@%u", cpu);
        emit_node(name);
        emit_prop_u32("reg", cpu);
        emit_prop_u32("capacity-dmips-mhz", cpu == 0 ? 1024u : 512u);
        emit_end_node();
    }
    emit_end_node();
    emit_end_node();
    return finish_generated_fdt(out, capacity);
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
    CHECK(chosen.reg == 0x100);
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
    CHECK(chosen.reg == 0x10100);

    static uint8_t blob2[4096];
    uint32_t total2 = build_fdt_v2(blob2, sizeof(blob2));
    CHECK(total2 > 0);
    struct sidecar_fdt_summary summary2;
    CHECK(sidecar_fdt_summarize(blob2, sizeof(blob2), &summary2) == 0);
    CHECK(summary2.cpu_count == 3);
    CHECK(summary2.has_memory && summary2.memory_base == 0x80000000ull);
    CHECK(summary2.memory_size == 0x40000000ull);
    CHECK(summary2.ram_bank_count == 2);
    CHECK(summary2.ram_banks[1].base == 0xa0000000ull);
    CHECK(summary2.ram_banks[1].size == 0x20000000ull);
    struct sidecar_fdt_ram_bank banks[4];
    uint32_t bank_count = 0;
    CHECK(sidecar_fdt_memory_banks(blob2, sizeof(blob2), banks, 4, &bank_count) == 0);
    CHECK(bank_count == 2);
    CHECK(banks[0].base == 0x80000000ull && banks[0].size == 0x40000000ull);
    CHECK(banks[1].base == 0xa0000000ull && banks[1].size == 0x20000000ull);
    CHECK(summary2.has_gic && summary2.gicd_base == 0x10000000ull);
    CHECK(summary2.gicr_base == 0x10040000ull);
    CHECK(summary2.psci_found && summary2.psci_use_hvc == 1);
    CHECK(summary2.psci_cpu_on == 0xc4000003u);
    uint64_t initrd_start = 0, initrd_end = 0;
    CHECK(sidecar_fdt_find_initrd(blob2, sizeof(blob2), &initrd_start, &initrd_end) == 0);
    CHECK(initrd_start == 0x88000000ull && initrd_end == 0x88800000ull);

    struct sidecar_fdt_cpu chosen2;
    CHECK(sidecar_fdt_pick_side_core(blob2, sizeof(blob2), &chosen2) == 0);
    CHECK(chosen2.reg == 1);
    CHECK(chosen2.has_status == 0);
    uint32_t before2 = 0;
    CHECK(sidecar_fdt_validate(blob2, sizeof(blob2), &before2) == 0);
    uint32_t strings_before2 = sidecar_read_be32(blob2 + 32);
    CHECK(sidecar_fdt_mark_status_fail(blob2, sizeof(blob2), &chosen2) == 0);
    uint32_t after2 = 0;
    CHECK(sidecar_fdt_validate(blob2, sizeof(blob2), &after2) == 0);
    CHECK(after2 == ((before2 + 20u + 3u) & ~3u));
    CHECK(sidecar_read_be32(blob2 + 32) == strings_before2);
    CHECK(sidecar_fdt_summarize(blob2, sizeof(blob2), &summary2) == 0);
    CHECK(summary2.cpu_count == 3);
    int found_fail = 0;
    for (int i = 0; i < summary2.cpu_count; i++) {
        if (summary2.cpus[i].reg == 1) {
            CHECK(summary2.cpus[i].has_status == 1);
            CHECK(memcmp(blob2 + summary2.cpus[i].status_offset, "fail", 5) == 0);
            found_fail = 1;
        }
    }
    CHECK(found_fail);
    CHECK(sidecar_fdt_pick_side_core(blob2, sizeof(blob2), &chosen2) == 0);
    CHECK(chosen2.reg == 2);
    struct sidecar_psci_info psci2;
    CHECK(sidecar_fdt_parse_psci(blob2, sizeof(blob2), &psci2) == 0);
    CHECK(psci2.use_hvc == 1 && psci2.cpu_on_id == 0xc4000003u);
    uint64_t gicd2 = 0, gicr2 = 0;
    CHECK(sidecar_fdt_find_gic(blob2, sizeof(blob2), &gicd2, NULL, &gicr2, NULL) == 0);
    CHECK(gicd2 == 0x10000000ull && gicr2 == 0x10040000ull);

    static uint8_t blob3[4096];
    uint32_t total3 = build_fdt_ok_status(blob3, sizeof(blob3));
    CHECK(total3 > 0);
    struct sidecar_fdt_summary summary3;
    struct sidecar_fdt_cpu chosen3;
    CHECK(sidecar_fdt_pick_side_core(blob3, sizeof(blob3), &chosen3) == 0);
    CHECK(chosen3.reg == 1 && chosen3.has_status == 1 && chosen3.status_length == 3);
    uint32_t strings_before3 = sidecar_read_be32(blob3 + 32);
    CHECK(sidecar_fdt_mark_status_fail(blob3, sizeof(blob3), &chosen3) == 0);
    uint32_t after3 = 0;
    CHECK(sidecar_fdt_validate(blob3, sizeof(blob3), &after3) == 0);
    CHECK(after3 == total3 + 4u);
    CHECK(sidecar_read_be32(blob3 + 32) == strings_before3);
    CHECK(sidecar_fdt_summarize(blob3, sizeof(blob3), &summary3) == 0);
    int found_short = 0;
    for (int i = 0; i < summary3.cpu_count; i++) {
        if (summary3.cpus[i].reg == 1) {
            CHECK(summary3.cpus[i].has_status == 1);
            CHECK(summary3.cpus[i].status_length == 5);
            CHECK(memcmp(blob3 + summary3.cpus[i].status_offset, "fail", 5) == 0);
            found_short = 1;
        }
    }
    CHECK(found_short);
    CHECK(sidecar_fdt_pick_side_core(blob3, sizeof(blob3), &chosen3) == 0);
    CHECK(chosen3.reg == 2);

    static uint8_t blob4[4096];
    uint32_t total4 = build_fdt_without_status_string(blob4, sizeof(blob4));
    CHECK(total4 > 0);
    struct sidecar_fdt_cpu chosen4;
    CHECK(sidecar_fdt_pick_side_core(blob4, sizeof(blob4), &chosen4) == 0);
    CHECK(chosen4.reg == 1 && chosen4.has_status == 0);
    uint32_t strings_before4 = sidecar_read_be32(blob4 + 32);
    CHECK(sidecar_fdt_mark_status_fail(blob4, sizeof(blob4), &chosen4) == 0);
    uint32_t after4 = 0;
    CHECK(sidecar_fdt_validate(blob4, sizeof(blob4), &after4) == 0);
    CHECK(after4 % 4u == 0u);
    CHECK(after4 == ((total4 + 27u + 3u) & ~3u));
    CHECK(sidecar_read_be32(blob4 + 32) == strings_before4 + 7u);
    struct sidecar_fdt_summary summary4;
    CHECK(sidecar_fdt_summarize(blob4, sizeof(blob4), &summary4) == 0);
    int found_insert = 0;
    for (int i = 0; i < summary4.cpu_count; i++) {
        if (summary4.cpus[i].reg == 1) {
            CHECK(summary4.cpus[i].has_status == 1);
            CHECK(memcmp(blob4 + summary4.cpus[i].status_offset, "fail", 5) == 0);
            found_insert = 1;
        }
    }
    CHECK(found_insert);

    printf("test_fdt: ok\n");
    return 0;
}
