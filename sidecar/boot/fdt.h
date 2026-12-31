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
#define FDT_MAX_DEPTH 16u
#define FDT_PSCI_CPU_ON_DEFAULT 0xc4000003u

struct sidecar_fdt_cpu {
    uint64_t reg;
    uint32_t capacity;
    int has_capacity;
    int has_status;
    uint32_t status_offset;
    uint32_t status_length;
    uint32_t insert_offset;
};

struct sidecar_fdt_ram_bank {
    uint64_t base;
    uint64_t size;
};

struct sidecar_fdt_summary {
    uint32_t totalsize;
    uint32_t boot_cpuid_phys;
    uint32_t root_addr_cells;
    uint32_t root_size_cells;
    int has_memory;
    uint64_t memory_base;
    uint64_t memory_size;
    int ram_bank_count;
    struct sidecar_fdt_ram_bank ram_banks[SIDECAR_MAX_RAM_BANKS];
    int has_initrd;
    uint64_t initrd_start;
    uint64_t initrd_end;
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

struct fdt_parse_node {
    uint32_t addr_cells;
    uint32_t size_cells;
    int is_cpus;
    int is_memory;
    int is_psci;
    int is_chosen;
    int is_cpu;
    int cpu_index;
    int compatible_gic;
    int has_ranges;
    uint32_t ranges_offset;
    uint32_t ranges_length;
    int reg_seen;
    uint32_t reg_offset;
    uint32_t reg_length;
    uint64_t reg_value;
    int initrd_start_seen;
    int initrd_end_seen;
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

static inline int fdt_string_list_contains(const uint8_t *value, uint32_t length,
                                           const char *needle) {
    uint32_t off = 0;
    while (off < length) {
        const char *entry = (const char *)(value + off);
        uint32_t remaining = length - off;
        uint32_t entry_len = 0;
        while (entry_len < remaining && entry[entry_len] != '\0')
            entry_len++;
        if (entry_len == remaining)
            return 0;
        if (sidecar_strcmp(entry, needle) == 0)
            return 1;
        off += entry_len + 1u;
    }
    return 0;
}

static inline uint64_t fdt_current_mpidr_affinity(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t mpidr = 0;
    __asm__ volatile("mrs %0, mpidr_el1" : "=r"(mpidr));
    /* Keep DTB/PSCI affinity layout: Aff3 stays in bits [39:32]. */
    return mpidr & 0x000000ff00ffffffull;
#else
    return 0;
#endif
}

static inline int fdt_read_number_prop(const uint8_t *value, uint32_t length, uint64_t *out) {
    if (length >= 8) {
        *out = fdt_read_be64(value);
        return 0;
    }
    if (length >= 4) {
        *out = sidecar_read_be32(value);
        return 0;
    }
    return -1;
}

static inline int fdt_translate_ranges(const uint8_t *bytes, const struct fdt_parse_node *parent,
                                       uint32_t grandparent_addr_cells, uint64_t address,
                                       uint64_t *out) {
    if (!parent->has_ranges || parent->ranges_length == 0) {
        *out = address;
        return 0;
    }
    uint32_t child_cells = parent->addr_cells;
    uint32_t parent_cells = grandparent_addr_cells;
    uint32_t size_cells = parent->size_cells;
    if (child_cells < 1 || child_cells > 2 || parent_cells < 1 || parent_cells > 2 ||
        size_cells < 1 || size_cells > 2)
        return -1;
    uint32_t entry_bytes = (child_cells + parent_cells + size_cells) * 4u;
    if (entry_bytes == 0 || parent->ranges_length % entry_bytes != 0)
        return -1;
    for (uint32_t off = 0; off < parent->ranges_length; off += entry_bytes) {
        uint32_t pos = parent->ranges_offset + off;
        uint64_t child_addr = 0, parent_addr = 0, size = 0;
        if (fdt_read_cells(bytes, pos, child_cells, &child_addr) != 0 ||
            fdt_read_cells(bytes, pos + child_cells * 4u, parent_cells, &parent_addr) != 0 ||
            fdt_read_cells(bytes, pos + (child_cells + parent_cells) * 4u, size_cells, &size) !=
                0)
            return -1;
        if (address >= child_addr && address - child_addr < size) {
            *out = parent_addr + (address - child_addr);
            return 0;
        }
    }
    return -1;
}

static inline void fdt_add_ram_bank(struct sidecar_fdt_summary *summary, uint64_t base,
                                    uint64_t size) {
    if (size == 0)
        return;
    if (!summary->has_memory) {
        summary->has_memory = 1;
        summary->memory_base = base;
        summary->memory_size = size;
    }
    if (summary->ram_bank_count < (int)SIDECAR_MAX_RAM_BANKS) {
        summary->ram_banks[summary->ram_bank_count].base = base;
        summary->ram_banks[summary->ram_bank_count].size = size;
        summary->ram_bank_count++;
    }
}

/* Parses a CPU node `reg` property into its MPIDR value using the enclosing
 * node's `#address-cells` (one or two cells). Returns 0 when the property is
 * a CPU reg and was parsed, -1 otherwise. */
static inline int sidecar_fdt_handle_reg_prop(const char *prop_name, const uint32_t *data,
                                              uint32_t len, int depth,
                                              struct fdt_parse_node *node) {
    if (!prop_name || !node || sidecar_strcmp(prop_name, "reg") != 0)
        return -1;
    if (depth == 3 && node->is_cpu && node->cpu_index >= 0) {
        uint32_t cells = node->addr_cells;
        if (cells != 1 && cells != 2)
            return -1;
        if (len < cells * 4u)
            return -1;
        uint64_t reg = 0;
        if (fdt_read_cells((const uint8_t *)data, 0, cells, &reg) != 0)
            return -1;
        node->reg_value = reg;
        return 0;
    }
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
    struct fdt_parse_node stack[FDT_MAX_DEPTH + 1u];
    sidecar_memset(stack, 0, sizeof(stack));

    while (pos + 4 <= struct_end) {
        uint32_t token_offset = pos;
        uint32_t token = sidecar_read_be32(bytes + pos);
        pos += 4;
        if (token == FDT_NOP)
            continue;
        if (token == FDT_END)
            break;
        if (token == FDT_BEGIN_NODE) {
            if (pos >= struct_end || depth >= FDT_MAX_DEPTH)
                return -1;
            const char *name = (const char *)(bytes + pos);
            uint32_t length = (uint32_t)sidecar_strlen(name) + 1u;
            if (pos + length > struct_end)
                return -1;
            pos += fdt_align4(length);
            depth++;
            struct fdt_parse_node *node = &stack[depth];
            sidecar_memset(node, 0, sizeof(*node));
            if (depth == 1) {
                node->addr_cells = 2;
                node->size_cells = 2;
            } else {
                node->addr_cells = stack[depth - 1u].addr_cells;
                node->size_cells = stack[depth - 1u].size_cells;
            }
            node->cpu_index = -1;
            if (depth == 2) {
                node->is_cpus = sidecar_strcmp(name, "cpus") == 0;
                node->is_psci = sidecar_strcmp(name, "psci") == 0;
                node->is_chosen = sidecar_strcmp(name, "chosen") == 0;
                node->is_memory = sidecar_strncmp(name, "memory", 6) == 0 &&
                                  (name[6] == '\0' || name[6] == '@');
            } else if (depth == 3 && stack[2].is_cpus) {
                int is_cpu = sidecar_strcmp(name, "cpu") == 0 ||
                             sidecar_strncmp(name, "cpu@", 4) == 0;
                if (is_cpu) {
                    if (summary->cpu_count >= 16)
                        return -1;
                    int index = summary->cpu_count++;
                    sidecar_memset(&summary->cpus[index], 0, sizeof(summary->cpus[index]));
                    summary->cpus[index].reg = (uint64_t)index;
                    node->is_cpu = 1;
                    node->cpu_index = index;
                }
            }
            continue;
        }
        if (token == FDT_END_NODE) {
            if (depth == 0)
                return -1;
            struct fdt_parse_node *node = &stack[depth];
            if (node->is_cpu && node->cpu_index >= 0)
                summary->cpus[node->cpu_index].insert_offset = token_offset;
            if (node->compatible_gic && node->reg_seen && depth >= 2) {
                const struct fdt_parse_node *parent = &stack[depth - 1u];
                uint32_t ac = parent->addr_cells;
                uint32_t sc = parent->size_cells;
                if ((ac == 1 || ac == 2) && (sc == 1 || sc == 2)) {
                    uint32_t entry_cells = ac + sc;
                    uint32_t entry_bytes = entry_cells * 4u;
                    if (node->reg_length >= entry_bytes * 2u &&
                        node->reg_offset + entry_bytes * 2u <= totalsize) {
                        uint64_t base0 = 0, size0 = 0, base1 = 0, size1 = 0;
                        uint32_t r0 = node->reg_offset;
                        uint32_t r1 = r0 + entry_bytes;
                        uint32_t gp_cells =
                            depth >= 3 ? stack[depth - 2u].addr_cells : parent->addr_cells;
                        if (fdt_read_cells(bytes, r0, ac, &base0) == 0 &&
                            fdt_read_cells(bytes, r0 + ac * 4u, sc, &size0) == 0 &&
                            fdt_read_cells(bytes, r1, ac, &base1) == 0 &&
                            fdt_read_cells(bytes, r1 + ac * 4u, sc, &size1) == 0) {
                            uint64_t pa0 = 0, pa1 = 0;
                            if (fdt_translate_ranges(bytes, parent, gp_cells, base0, &pa0) == 0 &&
                                fdt_translate_ranges(bytes, parent, gp_cells, base1, &pa1) == 0) {
                                summary->has_gic = 1;
                                summary->gicd_base = pa0;
                                summary->gicd_size = size0;
                                summary->gicr_base = pa1;
                                summary->gicr_size = size1;
                            }
                        }
                    }
                }
            }
            depth--;
            continue;
        }
        if (token == FDT_PROP) {
            if (depth == 0 || pos + 8 > struct_end)
                return -1;
            uint32_t length = sidecar_read_be32(bytes + pos);
            uint32_t name_offset = sidecar_read_be32(bytes + pos + 4);
            pos += 8;
            if (fdt_align4(length) > struct_end - pos)
                return -1;
            if (name_offset >= strings_size || strings + name_offset >= totalsize)
                return -1;
            const char *prop_name = (const char *)(bytes + strings + name_offset);
            const uint8_t *value = bytes + pos;
            uint32_t value_offset = pos;
            struct fdt_parse_node *node = &stack[depth];

            if (sidecar_strcmp(prop_name, "#address-cells") == 0 && length >= 4) {
                node->addr_cells = sidecar_read_be32(value);
                if (depth == 1)
                    summary->root_addr_cells = node->addr_cells;
            } else if (sidecar_strcmp(prop_name, "#size-cells") == 0 && length >= 4) {
                node->size_cells = sidecar_read_be32(value);
                if (depth == 1)
                    summary->root_size_cells = node->size_cells;
            } else if (sidecar_strcmp(prop_name, "ranges") == 0) {
                node->has_ranges = 1;
                node->ranges_offset = value_offset;
                node->ranges_length = length;
            } else if (sidecar_strcmp(prop_name, "compatible") == 0) {
                if (fdt_string_list_contains(value, length, "arm,gic-v3"))
                    node->compatible_gic = 1;
                if (fdt_string_list_contains(value, length, "arm,psci-0.2") ||
                    fdt_string_list_contains(value, length, "arm,psci-1.0")) {
                    node->is_psci = 1;
                    summary->psci_found = 1;
                }
            } else if (sidecar_strcmp(prop_name, "reg") == 0) {
                if (!node->reg_seen) {
                    node->reg_seen = 1;
                    node->reg_offset = value_offset;
                    node->reg_length = length;
                }
                sidecar_fdt_handle_reg_prop(prop_name, (const uint32_t *)value, length,
                                             depth, node);
                if (depth == 3 && node->is_cpu && node->cpu_index >= 0 && node->reg_seen) {
                    summary->cpus[node->cpu_index].reg = node->reg_value;
                }
                if (depth == 2 && node->is_memory) {
                    const struct fdt_parse_node *parent = &stack[1];
                    uint32_t ac = parent->addr_cells;
                    uint32_t sc = parent->size_cells;
                    if ((ac == 1 || ac == 2) && (sc == 1 || sc == 2)) {
                        uint32_t entry_bytes = (ac + sc) * 4u;
                        for (uint32_t off = 0; off + entry_bytes <= length; off += entry_bytes) {
                            uint64_t base = 0, size = 0;
                            if (fdt_read_cells(bytes, value_offset + off, ac, &base) == 0 &&
                                fdt_read_cells(bytes, value_offset + off + ac * 4u, sc, &size) ==
                                    0)
                                fdt_add_ram_bank(summary, base, size);
                        }
                    }
                }
            } else if (depth == 2 && node->is_psci) {
                if (sidecar_strcmp(prop_name, "method") == 0 && length >= 3) {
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
            } else if (depth == 2 && node->is_chosen) {
                uint64_t number = 0;
                if (sidecar_strcmp(prop_name, "linux,initrd-start") == 0 &&
                    fdt_read_number_prop(value, length, &number) == 0) {
                    summary->initrd_start = number;
                    node->initrd_start_seen = 1;
                } else if (sidecar_strcmp(prop_name, "linux,initrd-end") == 0 &&
                           fdt_read_number_prop(value, length, &number) == 0) {
                    summary->initrd_end = number;
                    node->initrd_end_seen = 1;
                }
            } else if (depth == 3 && node->is_cpu && node->cpu_index >= 0) {
                struct sidecar_fdt_cpu *cpu = &summary->cpus[node->cpu_index];
                if (sidecar_strcmp(prop_name, "status") == 0 && length >= 1) {
                    cpu->has_status = 1;
                    cpu->status_offset = value_offset;
                    cpu->status_length = length;
                } else if (sidecar_strcmp(prop_name, "capacity-dmips-mhz") == 0 &&
                           length >= 4) {
                    cpu->capacity = sidecar_read_be32(value);
                    cpu->has_capacity = 1;
                } else if (sidecar_strcmp(prop_name, "clock-frequency") == 0 && length >= 4 &&
                           !cpu->has_capacity) {
                    cpu->capacity = sidecar_read_be32(value);
                    cpu->has_capacity = 1;
                }
            }
            if (depth == 2 && node->is_chosen && node->initrd_start_seen &&
                node->initrd_end_seen && summary->initrd_end >= summary->initrd_start)
                summary->has_initrd = 1;
            pos += fdt_align4(length);
            continue;
        }
        return -1;
    }
    if (summary->psci_found && summary->psci_cpu_on == 0)
        summary->psci_cpu_on = FDT_PSCI_CPU_ON_DEFAULT;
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

static inline int sidecar_fdt_status_is_okay(const uint8_t *blob,
                                             const struct sidecar_fdt_cpu *cpu) {
    if (!cpu->has_status)
        return 1;
    if (cpu->status_length == 0)
        return 0;
    const char *status = (const char *)blob + cpu->status_offset;
    return sidecar_strncmp(status, "okay", 5) == 0 || sidecar_strcmp(status, "ok") == 0;
}

static inline int sidecar_fdt_pick_side_core(const void *blob, size_t capacity,
                                             struct sidecar_fdt_cpu *chosen) {
    struct sidecar_fdt_summary summary;
    if (!chosen || sidecar_fdt_summarize(blob, capacity, &summary) != 0)
        return -1;
    uint64_t current_affinity = fdt_current_mpidr_affinity();
    int best = -1;
    uint32_t best_capacity = 0;
    const uint8_t *bytes = (const uint8_t *)blob;
    for (int i = 0; i < summary.cpu_count; i++) {
        if (summary.cpus[i].reg == summary.boot_cpuid_phys ||
            summary.cpus[i].reg == current_affinity)
            continue;
        if (!sidecar_fdt_status_is_okay(bytes, &summary.cpus[i]))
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
    if (!cpu || sidecar_fdt_validate(blob, capacity, &totalsize) != 0)
        return -1;
    uint8_t *bytes = (uint8_t *)blob;
    if (cpu->has_status) {
        if (cpu->status_length == 0 || cpu->status_offset + cpu->status_length > totalsize ||
            cpu->status_offset < 12u ||
            sidecar_read_be32(bytes + cpu->status_offset - 12u) != FDT_PROP)
            return -1;
        uint32_t off_struct = sidecar_read_be32(bytes + 8);
        uint32_t size_struct = sidecar_read_be32(bytes + 36);
        uint32_t off_strings = sidecar_read_be32(bytes + 12);
        uint32_t off_rsv = sidecar_read_be32(bytes + 16);
        uint32_t length = cpu->status_length;
        uint32_t value_offset = cpu->status_offset;
        uint32_t old_aligned = fdt_align4(length);
        if (value_offset < off_struct + 12u || value_offset + old_aligned > totalsize)
            return -1;
        uint8_t *value = bytes + value_offset;
        if (value[0] == 'f' || value[0] == 'd')
            return 0;
        if (length >= 5u) {
            value[0] = 'f';
            value[1] = 'a';
            value[2] = 'i';
            value[3] = 'l';
            value[4] = '\0';
            for (uint32_t i = 5; i < old_aligned; i++)
                value[i] = 0;
            return 0;
        }
        /* Expand short status values such as "ok\0" in place by 4 bytes. */
        uint32_t new_aligned = 8u;
        uint32_t delta = new_aligned - old_aligned;
        if (delta == 0 || totalsize + delta > capacity)
            return -1;
        uint32_t insert_at = value_offset + old_aligned;
        for (uint32_t i = totalsize; i > insert_at; i--)
            bytes[i + delta - 1u] = bytes[i - 1u];
        for (uint32_t i = 0; i < delta; i++)
            bytes[insert_at + i] = 0;
        value = bytes + value_offset;
        value[0] = 'f';
        value[1] = 'a';
        value[2] = 'i';
        value[3] = 'l';
        value[4] = '\0';
        for (uint32_t i = 5; i < new_aligned; i++)
            value[i] = 0;
        fdt_write_be32(bytes + value_offset - 8u, 5u);
        if (off_strings >= insert_at)
            off_strings += delta;
        if (off_rsv >= insert_at)
            off_rsv += delta;
        fdt_write_be32(bytes + 4, totalsize + delta);
        fdt_write_be32(bytes + 12, off_strings);
        fdt_write_be32(bytes + 16, off_rsv);
        fdt_write_be32(bytes + 36, size_struct + delta);
        return 0;
    }
    uint32_t insert = cpu->insert_offset;
    uint32_t off_struct = sidecar_read_be32(bytes + 8);
    uint32_t size_struct = sidecar_read_be32(bytes + 36);
    uint32_t off_strings = sidecar_read_be32(bytes + 12);
    uint32_t size_strings = sidecar_read_be32(bytes + 32);
    uint32_t off_rsv = sidecar_read_be32(bytes + 16);
    if (off_struct + size_struct > totalsize || off_strings + size_strings > totalsize)
        return -1;
    if (insert < off_struct || insert + 4u > off_struct + size_struct ||
        sidecar_read_be32(bytes + insert) != FDT_END_NODE)
        return -1;
    int existing_name = -1;
    uint32_t cursor = 0;
    while (cursor < size_strings) {
        const char *str = (const char *)(bytes + off_strings + cursor);
        uint32_t remaining = size_strings - cursor;
        uint32_t length = 0;
        while (length < remaining && str[length] != '\0')
            length++;
        if (length == remaining)
            break;
        if (length == 6u && sidecar_memcmp(str, "status", 6) == 0) {
            existing_name = (int)cursor;
            break;
        }
        cursor += length + 1u;
    }
    int reuse_name = existing_name >= 0;
    if (!reuse_name && off_strings < off_struct + size_struct)
        return -1;
    const uint32_t prop_size = 20u;
    const uint32_t name_len = 7u;
    uint32_t extra_name = reuse_name ? 0u : name_len;
    uint32_t new_total = (totalsize + prop_size + extra_name + 3u) & ~3u;
    if (new_total > capacity)
        return -1;
    for (uint32_t i = totalsize; i > insert; i--)
        bytes[i + prop_size - 1u] = bytes[i - 1u];
    for (uint32_t i = totalsize + prop_size; i < new_total; i++)
        bytes[i] = 0;
    uint32_t new_off_strings = off_strings + (off_strings >= insert ? prop_size : 0u);
    uint32_t new_off_rsv = off_rsv + (off_rsv >= insert ? prop_size : 0u);
    uint32_t name_offset = reuse_name ? (uint32_t)existing_name : size_strings;
    uint8_t *prop = bytes + insert;
    fdt_write_be32(prop + 0, FDT_PROP);
    fdt_write_be32(prop + 4, 5u);
    fdt_write_be32(prop + 8, name_offset);
    prop[12] = 'f';
    prop[13] = 'a';
    prop[14] = 'i';
    prop[15] = 'l';
    prop[16] = '\0';
    prop[17] = 0;
    prop[18] = 0;
    prop[19] = 0;
    if (!reuse_name) {
        uint32_t name_pos = new_off_strings + size_strings;
        if (name_pos + name_len > new_total)
            return -1;
        bytes[name_pos + 0] = 's';
        bytes[name_pos + 1] = 't';
        bytes[name_pos + 2] = 'a';
        bytes[name_pos + 3] = 't';
        bytes[name_pos + 4] = 'u';
        bytes[name_pos + 5] = 's';
        bytes[name_pos + 6] = '\0';
    }
    fdt_write_be32(bytes + 4, new_total);
    fdt_write_be32(bytes + 12, new_off_strings);
    fdt_write_be32(bytes + 16, new_off_rsv);
    fdt_write_be32(bytes + 32, size_strings + extra_name);
    fdt_write_be32(bytes + 36, size_struct + prop_size);
    return 0;
}

static inline int sidecar_fdt_parse_psci(const void *blob, size_t capacity,
                                         struct sidecar_psci_info *info) {
    struct sidecar_fdt_summary summary;
    if (!info || sidecar_fdt_summarize(blob, capacity, &summary) != 0)
        return -1;
    if (!summary.psci_found)
        return -1;
    info->use_hvc = summary.psci_use_hvc;
    info->cpu_on_id =
        summary.psci_cpu_on == 0 ? FDT_PSCI_CPU_ON_DEFAULT : summary.psci_cpu_on;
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

static inline int sidecar_fdt_memory_banks(const void *blob, size_t capacity,
                                           struct sidecar_fdt_ram_bank *banks, uint32_t max_banks,
                                           uint32_t *count_out) {
    struct sidecar_fdt_summary summary;
    if (!count_out || sidecar_fdt_summarize(blob, capacity, &summary) != 0 ||
        summary.ram_bank_count <= 0)
        return -1;
    uint32_t count = (uint32_t)summary.ram_bank_count;
    if (count > max_banks)
        count = max_banks;
    if (banks) {
        for (uint32_t i = 0; i < count; i++)
            banks[i] = summary.ram_banks[i];
    }
    *count_out = count;
    return 0;
}

static inline int sidecar_fdt_find_initrd(const void *blob, size_t capacity, uint64_t *start_out,
                                          uint64_t *end_out) {
    struct sidecar_fdt_summary summary;
    if (sidecar_fdt_summarize(blob, capacity, &summary) != 0 || !summary.has_initrd)
        return -1;
    if (start_out)
        *start_out = summary.initrd_start;
    if (end_out)
        *end_out = summary.initrd_end;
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
