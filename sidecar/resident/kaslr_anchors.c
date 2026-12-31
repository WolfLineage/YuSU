/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"
#include "boot_common.h"

static int kernel_header_matches(const struct sidecar_kaslr_anchors *anchors, uint64_t pa) {
    if (pa == 0 || pa > UINT64_MAX - 64ull)
        return 0;
    if (sidecar_phys_read32(pa + 56u) != SIDECAR_ARM64_IMAGE_MAGIC)
        return 0;
    return sidecar_phys_read64(pa + 16u) == anchors->image_size;
}

static int candidate_overlaps_skip(uint64_t pa, uint64_t image_size, uint64_t skip_base,
                                   uint64_t skip_size) {
    if (skip_size == 0 || image_size == 0)
        return 0;
    uint64_t pa_end = pa + image_size;
    uint64_t skip_end = skip_base + skip_size;
    if (pa_end < pa || skip_end < skip_base)
        return 1;
    return pa < skip_end && skip_base < pa_end;
}

static int find_kernel_phys_base(const struct sidecar_kaslr_anchors *anchors,
                                 uint64_t hint_kernel_pa, const struct sidecar_mem_bank *banks,
                                 uint32_t bank_count, uint64_t skip_base, uint64_t skip_size,
                                 uint64_t *phys_out) {
    if (hint_kernel_pa != 0 &&
        !candidate_overlaps_skip(hint_kernel_pa, anchors->image_size, skip_base, skip_size) &&
        kernel_header_matches(anchors, hint_kernel_pa)) {
        *phys_out = hint_kernel_pa;
        return SIDECAR_OK;
    }
    if (!banks || bank_count == 0)
        return SIDECAR_ERR_NOT_FOUND;
    for (uint32_t i = 0; i < bank_count; i++) {
        uint64_t base = banks[i].base;
        uint64_t size = banks[i].size;
        if (size == 0)
            continue;
        uint64_t end = base + size;
        if (end < base)
            continue;
        uint64_t misalignment = base & 0x1fffffull;
        uint64_t start = base;
        if (misalignment != 0) {
            uint64_t bump = 0x200000ull - misalignment;
            if (end - base < bump)
                continue;
            start = base + bump;
        }
        for (uint64_t pa = start; pa < end && end - pa >= 64ull;) {
            if (anchors->image_size <= end - pa &&
                !candidate_overlaps_skip(pa, anchors->image_size, skip_base, skip_size) &&
                kernel_header_matches(anchors, pa)) {
                *phys_out = pa;
                return SIDECAR_OK;
            }
            if (end - pa < 0x200000ull)
                break;
            pa += 0x200000ull;
        }
    }
    return SIDECAR_ERR_NOT_FOUND;
}

int sidecar_validate_init_task(const struct sidecar_kernel_profile *profile,
                               const struct sidecar_kaslr_state *state) {
    if (!profile || !state)
        return SIDECAR_ERR_INVALID;
    uint64_t task = state->init_task_phys;
    if (sidecar_phys_read32(task + profile->task_pid) != 0)
        return SIDECAR_ERR_INVALID;
    if (sidecar_phys_read32(task + profile->task_tgid) != 0)
        return SIDECAR_ERR_INVALID;
    uint64_t next = sidecar_phys_read64(task + profile->task_tasks);
    uint64_t prev = sidecar_phys_read64(task + profile->task_tasks + 8u);
    if ((next >> 48) != 0xffffu || (prev >> 48) != 0xffffu)
        return SIDECAR_ERR_INVALID;
    uint64_t cred = sidecar_phys_read64(task + profile->task_cred);
    if ((cred >> 48) != 0xffffu)
        return SIDECAR_ERR_INVALID;
    return SIDECAR_OK;
}

int sidecar_resolve_kaslr_banks(const struct sidecar_kaslr_anchors *anchors,
                                const struct sidecar_kernel_profile *profile,
                                uint64_t hint_kernel_pa, const struct sidecar_mem_bank *banks,
                                uint32_t bank_count, uint64_t skip_base, uint64_t skip_size,
                                struct sidecar_kaslr_state *state) {
    if (!anchors || !state || !sidecar_anchors_valid(anchors))
        return SIDECAR_ERR_INVALID;
    if (anchors->va_bits != 39ull && anchors->va_bits != 48ull)
        return SIDECAR_ERR_INVALID;
    if (anchors->init_task_addr < anchors->text_addr ||
        anchors->kimage_voffset_addr < anchors->text_addr ||
        anchors->memstart_addr_addr < anchors->text_addr)
        return SIDECAR_ERR_INVALID;
    uint64_t init_offset = anchors->init_task_addr - anchors->text_addr;
    uint64_t kimage_offset = anchors->kimage_voffset_addr - anchors->text_addr;
    uint64_t memstart_offset = anchors->memstart_addr_addr - anchors->text_addr;
    if (init_offset >= anchors->image_size || kimage_offset + 8u > anchors->image_size ||
        memstart_offset + 8u > anchors->image_size)
        return SIDECAR_ERR_INVALID;

    uint64_t kernel_phys = 0;
    int rc = find_kernel_phys_base(anchors, hint_kernel_pa, banks, bank_count, skip_base,
                                   skip_size, &kernel_phys);
    if (rc != SIDECAR_OK)
        return rc;

    uint64_t kimage_voffset = sidecar_phys_read64(kernel_phys + kimage_offset);
    if (kimage_voffset == 0)
        return SIDECAR_ERR_INVALID;
    uint64_t runtime_text = kernel_phys + kimage_voffset;
    if (runtime_text < kernel_phys || (runtime_text >> 48) != 0xffffu)
        return SIDECAR_ERR_INVALID;
    int64_t memstart = (int64_t)sidecar_phys_read64(kernel_phys + memstart_offset);
    if ((memstart & 0x1fffffll) != 0)
        return SIDECAR_ERR_INVALID;

    state->kernel_phys_base = kernel_phys;
    state->runtime_text_va = runtime_text;
    state->runtime_kimage_voffset = kimage_voffset;
    state->runtime_memstart_addr = (uint64_t)memstart;
    state->kaslr_slide = runtime_text - anchors->text_addr;
    state->init_task_phys = kernel_phys + init_offset;
    if (profile) {
        rc = sidecar_validate_init_task(profile, state);
        if (rc != SIDECAR_OK)
            return rc;
    }
    return SIDECAR_OK;
}

int sidecar_resolve_kaslr(const struct sidecar_kaslr_anchors *anchors,
                          const struct sidecar_kernel_profile *profile, uint64_t ram_base,
                          uint64_t ram_size, struct sidecar_kaslr_state *state) {
    struct sidecar_mem_bank bank;
    bank.base = ram_base;
    bank.size = ram_size;
    return sidecar_resolve_kaslr_banks(anchors, profile, 0, &bank, 1, 0, 0, state);
}
