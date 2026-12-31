/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"
#include "boot_common.h"

static int find_kernel_phys_base(const struct sidecar_kaslr_anchors *anchors, uint64_t ram_base,
                                 uint64_t ram_size, uint64_t *phys_out) {
    uint64_t start = (ram_base + 0x1fffffull) & ~0x1fffffull;
    uint64_t end = ram_base + ram_size;
    if (end < ram_base)
        return SIDECAR_ERR_INVALID;
    for (uint64_t pa = start; pa + 0x200000ull <= end; pa += 0x200000ull) {
        if (sidecar_phys_read32(pa + 56) != SIDECAR_ARM64_IMAGE_MAGIC)
            continue;
        uint64_t image_size = sidecar_phys_read64(pa + 16);
        if (image_size == anchors->image_size) {
            *phys_out = pa;
            return SIDECAR_OK;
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

int sidecar_resolve_kaslr(const struct sidecar_kaslr_anchors *anchors,
                          const struct sidecar_kernel_profile *profile, uint64_t ram_base,
                          uint64_t ram_size, struct sidecar_kaslr_state *state) {
    if (!anchors || !state || !sidecar_anchors_valid(anchors))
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
    int rc = find_kernel_phys_base(anchors, ram_base, ram_size, &kernel_phys);
    if (rc != SIDECAR_OK)
        return rc;

    uint64_t kimage_voffset = sidecar_phys_read64(kernel_phys + kimage_offset);
    if (kimage_voffset == 0)
        return SIDECAR_ERR_INVALID;
    uint64_t runtime_text = kernel_phys + kimage_voffset;
    if ((runtime_text >> 48) != 0xffffu)
        return SIDECAR_ERR_INVALID;
    uint64_t memstart = sidecar_phys_read64(kernel_phys + memstart_offset);
    if ((memstart & 0x1fffffull) != 0 || memstart >= (1ull << 48))
        return SIDECAR_ERR_INVALID;

    state->kernel_phys_base = kernel_phys;
    state->runtime_text_va = runtime_text;
    state->runtime_kimage_voffset = kimage_voffset;
    state->runtime_memstart_addr = memstart;
    state->kaslr_slide = runtime_text - anchors->text_addr;
    state->init_task_phys = kernel_phys + init_offset;
    if (profile) {
        rc = sidecar_validate_init_task(profile, state);
        if (rc != SIDECAR_OK)
            return rc;
    }
    return SIDECAR_OK;
}
