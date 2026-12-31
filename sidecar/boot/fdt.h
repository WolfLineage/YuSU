/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef YUSU_SIDECAR_FDT_H
#define YUSU_SIDECAR_FDT_H

#include <stddef.h>
#include <stdint.h>

#include "boot_common.h"

#define FDT_MAGIC 0xd00dfeedu
#define FDT_BEGIN_NODE 1u
#define FDT_END_NODE 2u
#define FDT_PROP 3u
#define FDT_NOP 4u
#define FDT_END 9u
#define FDT_HEADER_SIZE 40u

struct sidecar_fdt_cpu {
    uint64_t reg;
    uint32_t capacity;
    int has_capacity;
    int has_status;
    uint32_t status_offset;
    uint32_t status_length;
};

struct sidecar_fdt_summary {
    uint32_t totalsize;
    uint32_t boot_cpuid_phys;
    uint32_t root_addr_cells;
    uint32_t root_size_cells;
    int has_memory;
    uint64_t memory_base;
    uint64_t memory_size;
    int has_gic;
    uint64_t gicd_base;
    uint64_t gicd_size;
    uint64_t gicr_base;
    uint64_t gicr_size;
    int psci_found;
    int psci_use_hvc;
    uint32_t psci_cpu_on;
    int cpu_count;
    struct sidecar_fdt_cpu cpus[16];
};

struct sidecar_psci_info {
    int use_hvc;
    uint32_t cpu_on_id;
};

static inline uint32_t fdt_align4(uint32_t value) {
    return (value + 3u) & ~3u;
}

static inline uint64_t fdt_read_be64(const uint8_t *p) {
    return ((uint64_t)sidecar_read_be32(p) << 32) | sidecar_read_be32(p + 4);
}

static inline void fdt_write_be32(uint8_t *p, uint32_t value) {
    p[0] = (uint8_t)(value >> 24);
    p[1] = (uint8_t)(value >> 16);
    p[2] = (uint8_t)(value >> 8);
    p[3] = (uint8_t)value;
}

static inline void fdt_write_be64(uint8_t *p, uint64_t value) {
    fdt_write_be32(p, (uint32_t)(value >> 32));
    fdt_write_be32(p + 4, (uint32_t)value);
}

static inline int sidecar_fdt_validate(const void *blob, size_t capacity, uint32_t *totalsize_out) {
    if (capacity < FDT_HEADER_SIZE || !blob)
        return -1;
    const uint8_t *bytes = (const uint8_t *)blob;
    if (sidecar_read_be32(bytes) != FDT_MAGIC)
        return -1;
    uint32_t totalsize = sidecar_read_be32(bytes + 4);
    uint32_t off_struct = sidecar_read_be32(bytes + 8);
    uint32_t off_strings = sidecar_read_be32(bytes + 12);
    uint32_t off_rsvmap = sidecar_read_be32(bytes + 16);
    uint32_t version = sidecar_read_be32(bytes + 20);
    uint32_t last_comp = sidecar_read_be32(bytes + 24);
    uint32_t size_strings = sidecar_read_be32(bytes + 32);
    uint32_t size_struct = sidecar_read_be32(bytes + 36);
    if (totalsize < FDT_HEADER_SIZE || totalsize > capacity || version < 16 || last_comp > 17)
        return -1;
    if (off_struct < FDT_HEADER_SIZE || off_struct > totalsize || size_struct > totalsize - off_struct)
        return -1;
    if (off_strings < FDT_HEADER_SIZE || off_strings > totalsize || size_strings > totalsize - off_strings)
        return -1;
    if (off_rsvmap < FDT_HEADER_SIZE || off_rsvmap > totalsize)
        return -1;
    if (totalsize_out)
        *totalsize_out = totalsize;
    return 0;
}

static inline int fdt_read_cells(const uint8_t *bytes, uint32_t offset, uint32_t cells,
                                 uint64_t *value_out) {
    if (cells == 0 || cells > 2)
        return -1;
    uint64_t value = 0;
    for (uint32_t i = 0; i < cells; i++)
        value = (value << 32) | sidecar_read_be32(bytes + offset + i * 4);
    *value_out = value;
    return 0;
}

/* Walks the FDT structure block and fills a compact summary. */
static inline int sidecar_fdt_summarize(const void *blob, size_t capacity,
                                        struct sidecar_fdt_summary *summary) {
    if (!summary)
        return -1;
    sidecar_memset(summary, 0, sizeof(*summary));
    summary->root_addr_cells = 2;
    summary->root_size_cells = 2;
    uint32_t totalsize = 0;
    if (sidecar_fdt_validate(blob, capacity, &totalsize) != 0)
        return -1;
    const uint8_t *bytes = (const uint8_t *)blob;
    summary->totalsize = totalsize;
    summary->boot_cpuid_phys = sidecar_read_be32(bytes + 28);
    uint32_t pos = sidecar_read_be32(bytes + 8);
    uint32_t struct_end = pos + sidecar_read_be32(bytes + 36);
    uint32_t strings = sidecar_read_be32(bytes + 12);
    uint32_t strings_size = sidecar_read_be32(bytes + 32);
    uint32_t depth = 0;
    int in_cpus = 0;
    int in_psci = 0;
    int in_memory = 0;
    int gic_candidate = 0;
    int current_cpu = -1;
    uint32_t cpus_addr_cells = 1;
    int mem_regions = 0;
    int gic_regions = 0;

    while (pos + 4 <= struct_end) {
        uint32_t token = sidecar_read_be32(bytes + pos);
        pos += 4;
        if (token == FDT_NOP)
            continue;
        if (token == FDT_END)
            break;
        if (token == FDT_BEGIN_NODE) {
            if (pos >= struct_end)
                return -1;
            const char *name = (const char *)(bytes + pos);
            uint32_t length = (uint32_t)sidecar_strlen(name) + 1u;
            if (pos + length > struct_end)
                return -1;
            pos += fdt_align4(length);
            depth++;
            if (depth == 1) {
                in_cpus = 0;
                in_psci = 0;
                in_memory = 0;
                gic_candidate = 0;
                current_cpu = -1;
            } else if (depth == 2) {
                in_cpus = sidecar_strcmp(name, "cpus") == 0;
                in_psci = sidecar_strcmp(name, "psci") == 0;
                in_memory = sidecar_strncmp(name, "memory", 6) == 0;
                gic_candidate = sidecar_strncmp(name, "interrupt-controller", 20) == 0;
                current_cpu = -1;
            } else if (depth == 3 && in_cpus && sidecar_strncmp(name, "cpu", 3) == 0) {
                if (summary->cpu_count >= 16)
                    return -1;
                current_cpu = summary->cpu_count++;
                sidecar_memset(&summary->cpus[current_cpu], 0,
                               sizeof(summary->cpus[current_cpu]));
                summary->cpus[current_cpu].reg = (uint64_t)current_cpu;
            }
            continue;
        }
        if (token == FDT_END_NODE) {
            if (depth == 3 && current_cpu >= 0)
                current_cpu = -1;
            if (depth == 2) {
                in_cpus = 0;
                in_psci = 0;
                in_memory = 0;
                gic_candidate = 0;
            }
            if (depth == 0)
                return -1;
            depth--;
            continue;
        }
        if (token == FDT_PROP) {
            if (pos + 8 > struct_end)
                return -1;
            uint32_t length = sidecar_read_be32(bytes + pos);
            uint32_t name_offset = sidecar_read_be32(bytes + pos + 4);
            pos += 8;
            if (pos + fdt_align4(length) > struct_end)
                return -1;
            if (name_offset >= strings_size || strings + name_offset >= totalsize)
                return -1;
            const char *prop_name = (const char *)(bytes + strings + name_offset);
            const uint8_t *value = bytes + pos;
            uint32_t value_offset = pos;
            if (depth == 1) {
                if (sidecar_strcmp(prop_name, "#address-cells") == 0 && length >= 4)
                    summary->root_addr_cells = sidecar_read_be32(value);
                else if (sidecar_strcmp(prop_name, "#size-cells") == 0 && length >= 4)
                    summary->root_size_cells = sidecar_read_be32(value);
            } else if (depth == 2 && in_cpus) {
                if (sidecar_strcmp(prop_name, "#address-cells") == 0 && length >= 4)
                    cpus_addr_cells = sidecar_read_be32(value);
            } else if (depth == 2 && in_psci) {
                if (sidecar_strcmp(prop_name, "method") == 0 && length >= 4) {
                    if (sidecar_strncmp((const char *)value, "hvc", 3) == 0) {
                        summary->psci_use_hvc = 1;
                        summary->psci_found = 1;
                    } else if (sidecar_strncmp((const char *)value, "smc", 3) == 0) {
                        summary->psci_use_hvc = 0;
                        summary->psci_found = 1;
                    }
                } else if (sidecar_strcmp(prop_name, "cpu_on") == 0 && length >= 4) {
                    summary->psci_cpu_on = sidecar_read_be32(value);
                }
            } else if (depth == 2 && in_memory) {
                if (sidecar_strcmp(prop_name, "reg") == 0 && mem_regions == 0) {
                    uint64_t base = 0, size = 0;
                    uint32_t base_cells = summary->root_addr_cells;
                    uint32_t size_cells = summary->root_size_cells;
                    if (length >= (base_cells + size_cells) * 4u &&
                        fdt_read_cells(bytes, value_offset, base_cells, &base) == 0 &&
                        fdt_read_cells(bytes, value_offset + base_cells * 4u, size_cells, &size) ==
                            0) {
                        summary->has_memory = 1;
                        summary->memory_base = base;
                        summary->memory_size = size;
                        mem_regions++;
                    }
                }
            } else if (depth == 2 && gic_candidate) {
                if (sidecar_strcmp(prop_name, "compatible") == 0) {
                    for (uint32_t off = 0; off < length;) {
                        const char *entry = (const char *)(value + off);
                        uint32_t entry_len = (uint32_t)sidecar_strlen(entry) + 1u;
                        if (sidecar_strcmp(entry, "arm,gic-v3") == 0) {
                            summary->has_gic = 1;
                        }
                        off += entry_len;
                    }
                } else if (sidecar_strcmp(prop_name, "reg") == 0 && gic_regions == 0) {
                    uint32_t cells = summary->root_addr_cells + summary->root_size_cells;
                    if (length >= cells * 8u) {
                        uint64_t base0 = 0, size0 = 0, base1 = 0, size1 = 0;
                        uint32_t addr_cells = summary->root_addr_cells;
                        uint32_t size_cells = summary->root_size_cells;
                        if (fdt_read_cells(bytes, value_offset, addr_cells, &base0) == 0 &&
                            fdt_read_cells(bytes, value_offset + addr_cells * 4u, size_cells,
                                           &size0) == 0 &&
                            fdt_read_cells(bytes, value_offset + cells * 4u, addr_cells,
                                           &base1) == 0 &&
                            fdt_read_cells(bytes, value_offset + cells * 4u + addr_cells * 4u,
                                           size_cells, &size1) == 0) {
                            summary->gicd_base = base0;
                            summary->gicd_size = size0;
                            summary->gicr_base = base1;
                            summary->gicr_size = size1;
                            gic_regions++;
                        }
                    }
                }
            } else if (depth == 3 && in_cpus && current_cpu >= 0) {
                struct sidecar_fdt_cpu *cpu = &summary->cpus[current_cpu];
                if (sidecar_strcmp(prop_name, "reg") == 0 && length >= 4) {
                    if (cpus_addr_cells == 2 && length >= 8)
                        cpu->reg = ((uint64_t)sidecar_read_be32(value) << 32) |
                                   sidecar_read_be32(value + 4);
                    else
                        cpu->reg = sidecar_read_be32(value);
                } else if (sidecar_strcmp(prop_name, "status") == 0 && length >= 5) {
                    cpu->has_status = 1;
                    cpu->status_offset = value_offset;
                    cpu->status_length = length;
                } else if (sidecar_strcmp(prop_name, "capacity-dmips-mhz") == 0 && length >= 4) {
                    cpu->capacity = sidecar_read_be32(value);
                    cpu->has_capacity = 1;
                } else if (sidecar_strcmp(prop_name, "clock-frequency") == 0 && length >= 4 &&
                           !cpu->has_capacity) {
                    cpu->capacity = sidecar_read_be32(value);
                    cpu->has_capacity = 1;
                }
            }
            pos += fdt_align4(length);
            continue;
        }
        return -1;
    }
    return 0;
}

static inline int sidecar_fdt_add_memreserve(void *blob, size_t capacity, uint64_t address,
                                             uint64_t size) {
    uint32_t totalsize = 0;
    if (sidecar_fdt_validate(blob, capacity, &totalsize) != 0)
        return -1;
    if (address == 0 && size == 0)
        return -1;
    uint8_t *bytes = (uint8_t *)blob;
    uint32_t off_rsv = sidecar_read_be32(bytes + 16);
    uint32_t pos = off_rsv;
    uint32_t end = totalsize;
    int found = 0;
    while (pos + 16 <= end) {
        uint64_t addr = fdt_read_be64(bytes + pos);
        uint64_t len = fdt_read_be64(bytes + pos + 8);
        if (addr == 0 && len == 0) {
            found = 1;
            break;
        }
        pos += 16;
    }
    if (!found || totalsize + 16 > capacity)
        return -1;
    for (uint32_t i = totalsize; i > pos; i--)
        bytes[i + 15] = bytes[i - 1];
    fdt_write_be64(bytes + pos, address);
    fdt_write_be64(bytes + pos + 8, size);
    for (uint32_t i = 0; i < 16; i++)
        bytes[pos + 16 + i] = 0;
    uint32_t new_total = totalsize + 16;
    uint32_t off_struct = sidecar_read_be32(bytes + 8) + 16;
    uint32_t off_strings = sidecar_read_be32(bytes + 12) + 16;
    fdt_write_be32(bytes + 4, new_total);
    fdt_write_be32(bytes + 8, off_struct);
    fdt_write_be32(bytes + 12, off_strings);
    return 0;
}

static inline int sidecar_fdt_pick_side_core(const void *blob, size_t capacity,
                                             struct sidecar_fdt_cpu *chosen) {
    struct sidecar_fdt_summary summary;
    if (!chosen || sidecar_fdt_summarize(blob, capacity, &summary) != 0)
        return -1;
    int boot_index = -1;
    for (int i = 0; i < summary.cpu_count; i++) {
        if (summary.cpus[i].reg == summary.boot_cpuid_phys) {
            boot_index = i;
            break;
        }
    }
    if (boot_index < 0)
        boot_index = 0;
    int best = -1;
    uint32_t best_capacity = 0;
    for (int i = 0; i < summary.cpu_count; i++) {
        if (i == boot_index || !summary.cpus[i].has_status)
            continue;
        uint32_t capacity_value =
            summary.cpus[i].has_capacity ? summary.cpus[i].capacity : 0xffffffffu;
        if (best < 0 || capacity_value < best_capacity) {
            best = i;
            best_capacity = capacity_value;
        }
    }
    if (best < 0)
        return -1;
    *chosen = summary.cpus[best];
    return 0;
}

static inline int sidecar_fdt_mark_status_fail(void *blob, size_t capacity,
                                               const struct sidecar_fdt_cpu *cpu) {
    uint32_t totalsize = 0;
    if (!cpu || !cpu->has_status || sidecar_fdt_validate(blob, capacity, &totalsize) != 0)
        return -1;
    if (cpu->status_offset + 5u > totalsize || cpu->status_length < 5u)
        return -1;
    uint8_t *value = (uint8_t *)blob + cpu->status_offset;
    value[0] = 'f';
    value[1] = 'a';
    value[2] = 'i';
    value[3] = 'l';
    value[4] = '\0';
    for (uint32_t i = 5; i < cpu->status_length; i++)
        value[i] = 0;
    return 0;
}

static inline int sidecar_fdt_parse_psci(const void *blob, size_t capacity,
                                         struct sidecar_psci_info *info) {
    struct sidecar_fdt_summary summary;
    if (!info || sidecar_fdt_summarize(blob, capacity, &summary) != 0)
        return -1;
    if (!summary.psci_found || summary.psci_cpu_on == 0)
        return -1;
    info->use_hvc = summary.psci_use_hvc;
    info->cpu_on_id = summary.psci_cpu_on;
    return 0;
}

static inline int sidecar_fdt_find_memory(const void *blob, size_t capacity, uint64_t *base,
                                          uint64_t *size) {
    struct sidecar_fdt_summary summary;
    if (sidecar_fdt_summarize(blob, capacity, &summary) != 0 || !summary.has_memory)
        return -1;
    if (base)
        *base = summary.memory_base;
    if (size)
        *size = summary.memory_size;
    return 0;
}

static inline int sidecar_fdt_find_gic(const void *blob, size_t capacity, uint64_t *gicd_base,
                                       uint64_t *gicd_size, uint64_t *gicr_base,
                                       uint64_t *gicr_size) {
    struct sidecar_fdt_summary summary;
    if (sidecar_fdt_summarize(blob, capacity, &summary) != 0 || !summary.has_gic ||
        summary.gicd_base == 0 || summary.gicr_base == 0)
        return -1;
    if (gicd_base)
        *gicd_base = summary.gicd_base;
    if (gicd_size)
        *gicd_size = summary.gicd_size;
    if (gicr_base)
        *gicr_base = summary.gicr_base;
    if (gicr_size)
        *gicr_size = summary.gicr_size;
    return 0;
}

#endif /* YUSU_SIDECAR_FDT_H */
