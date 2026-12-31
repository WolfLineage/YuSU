/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef YUSU_SIDECAR_PROFILE_H
#define YUSU_SIDECAR_PROFILE_H

#include <stdint.h>

#define SIDECAR_PROFILE_MAGIC 0x53445052u /* "SDPR" */
#define SIDECAR_PROFILE_VERSION 1u
#define SIDECAR_PROFILE_SIZE 256u

#define SIDECAR_ANCHORS_MAGIC 0x53414e43u /* "SANC" */
#define SIDECAR_ANCHORS_VERSION 1u
#define SIDECAR_ANCHORS_SIZE 128u

#define SIDECAR_OFFSET_NONE 0xffffu
#define SIDECAR_PROFILE_FLAG_SKIP_SECCOMP (1u << 0)
#define SIDECAR_SELINUX_NONE 0u
#define SIDECAR_SELINUX_TASK 1u
#define SIDECAR_SELINUX_CRED 2u

/* Fixed 256-byte layout shared byte-for-byte with Rust. */
struct sidecar_kernel_profile {
    uint32_t magic;
    uint32_t version;
    uint32_t size;
    uint32_t flags;

    uint16_t task_size;
    uint16_t task_tasks;
    uint16_t task_pid;
    uint16_t task_tgid;
    uint16_t task_comm;
    uint16_t task_comm_size;
    uint16_t task_mm;
    uint16_t task_cred;
    uint16_t task_real_cred;
    uint16_t task_thread_info;
    uint16_t task_thread_info_flags;

    uint16_t mm_size;
    uint16_t mm_pgd;

    uint16_t cred_size;
    uint16_t cred_usage;
    uint16_t cred_uid;
    uint16_t cred_gid;
    uint16_t cred_suid;
    uint16_t cred_sgid;
    uint16_t cred_euid;
    uint16_t cred_egid;
    uint16_t cred_fsuid;
    uint16_t cred_fsgid;
    uint16_t cred_cap_inheritable;
    uint16_t cred_cap_permitted;
    uint16_t cred_cap_effective;
    uint16_t cred_cap_bset;
    uint16_t cred_cap_ambient;
    uint16_t cred_security;

    uint16_t selinux_sid;
    uint16_t selinux_kind;
    uint16_t uid_size;
    uint16_t cap_size;
    uint16_t sid_size;
    uint16_t reserved0[6];

    uint32_t checksum;
    uint8_t reserved[156];
};

/* Fixed 128-byte KASLR anchor block shared byte-for-byte with Rust. */
struct sidecar_kaslr_anchors {
    uint32_t magic;
    uint32_t version;
    uint32_t size;
    uint32_t flags;

    uint64_t text_addr;
    uint64_t init_task_addr;
    uint64_t kimage_voffset_addr;
    uint64_t memstart_addr_addr;
    uint64_t swapper_pg_dir_addr;
    uint64_t image_size;
    uint64_t page_offset;
    uint64_t va_bits;
    uint64_t reserved0;

    uint32_t checksum;
    uint8_t reserved[36];
};

#if defined(__cplusplus)
#define SIDECAR_STATIC_ASSERT(cond, msg) static_assert(cond, msg)
#else
#define SIDECAR_STATIC_ASSERT(cond, msg) _Static_assert(cond, msg)
#endif

SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_kernel_profile) == SIDECAR_PROFILE_SIZE,
                      "sidecar_kernel_profile must be 256 bytes");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_kaslr_anchors) == SIDECAR_ANCHORS_SIZE,
                      "sidecar_kaslr_anchors must be 128 bytes");
SIDECAR_STATIC_ASSERT(__builtin_offsetof(struct sidecar_kernel_profile, checksum) == 96u,
                      "profile checksum offset mismatch");
SIDECAR_STATIC_ASSERT(__builtin_offsetof(struct sidecar_kaslr_anchors, checksum) == 88u,
                      "anchors checksum offset mismatch");
SIDECAR_STATIC_ASSERT(__builtin_offsetof(struct sidecar_kaslr_anchors, va_bits) == 72u,
                      "anchors va_bits offset mismatch");

#endif /* YUSU_SIDECAR_PROFILE_H */
