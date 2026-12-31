/* SPDX-License-Identifier: GPL-2.0-only */
#include <stdio.h>
#include <string.h>

#include "boot_common.h"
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
    struct sidecar_kaslr_anchors anchors;
    memset(&anchors, 0, sizeof(anchors));
    anchors.magic = SIDECAR_ANCHORS_MAGIC;
    anchors.version = SIDECAR_ANCHORS_VERSION;
    anchors.size = SIDECAR_ANCHORS_SIZE;
    anchors.text_addr = 0xffffffc008000000ull;
    anchors.init_task_addr = anchors.text_addr + 0x100000ull;
    anchors.kimage_voffset_addr = anchors.text_addr + 0x2000ull;
    anchors.memstart_addr_addr = anchors.text_addr + 0x2008ull;
    anchors.image_size = 0x200000ull;
    anchors.page_offset = 0xffff000000000000ull;
    anchors.checksum = sidecar_checksum_skip(&anchors, sizeof(anchors), 88, 4);
    CHECK(sidecar_anchors_valid(&anchors));

    struct sidecar_kernel_profile profile;
    memset(&profile, 0, sizeof(profile));
    profile.magic = SIDECAR_PROFILE_MAGIC;
    profile.version = SIDECAR_PROFILE_VERSION;
    profile.size = SIDECAR_PROFILE_SIZE;
    profile.task_size = 96;
    profile.task_pid = 16;
    profile.task_tgid = 20;
    profile.task_tasks = 0;
    profile.task_cred = 48;
    profile.checksum = sidecar_checksum_skip(&profile, sizeof(profile), 96, 4);
    CHECK(sidecar_profile_valid(&profile));

    uint64_t kernel_phys = 0x90000000ull;
    uint64_t runtime_text = 0xffffffc090000000ull;
    uint64_t kimage_voffset = runtime_text - kernel_phys;
    sidecar_phys_write32(kernel_phys + 56, SIDECAR_ARM64_IMAGE_MAGIC);
    sidecar_phys_write64(kernel_phys + 16, 0x200000ull);
    sidecar_phys_write64(kernel_phys + 0x2000, kimage_voffset);
    sidecar_phys_write64(kernel_phys + 0x2008, 0x80000000ull);
    uint64_t init_task = kernel_phys + 0x100000ull;
    sidecar_phys_write32(init_task + 16, 0);
    sidecar_phys_write32(init_task + 20, 0);
    sidecar_phys_write64(init_task + 0, runtime_text + 0x200000ull);
    sidecar_phys_write64(init_task + 8, runtime_text + 0x200000ull);
    sidecar_phys_write64(init_task + 48, 0xffff000000010000ull);

    struct sidecar_kaslr_state state;
    CHECK(sidecar_resolve_kaslr(&anchors, &profile, 0x80000000ull, 0x20000000ull, &state) ==
          SIDECAR_OK);
    CHECK(state.kernel_phys_base == kernel_phys);
    CHECK(state.runtime_text_va == runtime_text);
    CHECK(state.kaslr_slide == runtime_text - anchors.text_addr);
    CHECK(state.runtime_memstart_addr == 0x80000000ull);
    CHECK(state.init_task_phys == init_task);

    struct sidecar_kaslr_anchors tampered = anchors;
    tampered.checksum ^= 1u;
    CHECK(sidecar_resolve_kaslr(&tampered, &profile, 0x80000000ull, 0x20000000ull, &state) ==
          SIDECAR_ERR_INVALID);

    sidecar_phys_write32(init_task + 16, 7);
    CHECK(sidecar_resolve_kaslr(&anchors, &profile, 0x80000000ull, 0x20000000ull, &state) ==
          SIDECAR_ERR_INVALID);
    printf("test_kaslr_anchors: ok\n");
    return 0;
}
