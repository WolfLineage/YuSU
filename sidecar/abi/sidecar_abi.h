/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef YUSU_SIDECAR_ABI_H
#define YUSU_SIDECAR_ABI_H

#include <stdint.h>
#include "sidecar_profile.h"

/* ABI version and magic values. */
#define SIDECAR_ABI_VERSION 1u
#define SIDECAR_ARM64_IMAGE_MAGIC 0x644d5241u /* "ARM\x64" */
#define SIDECAR_MANIFEST_MAGIC 0x4e414d53u    /* "SMAN" */
#define SIDECAR_MANIFEST_VERSION 1u
#define SIDECAR_MANIFEST_SIZE 512u
#define SIDECAR_BOOT_TRACE_MAGIC 0x53425452u  /* "SBTR" */
#define SIDECAR_BOOT_TRACE_VERSION 1u
#define SIDECAR_BOOT_TRACE_SIZE 4096u
#define SIDECAR_SA_MAILBOX_MAGIC 0x53414258u  /* "SABX" */
#define SIDECAR_SA_MAILBOX_VERSION 1u
#define SIDECAR_SA_MAILBOX_VA 0x6000000000ull
#define SIDECAR_SA_MAILBOX_SIZE 4096u

/* Manifest flags. */
#define SIDECAR_MANIFEST_FLAG_FAILOVER (1u << 0)

/* Reserved memory layout (4 MiB total, 2 MiB aligned). */
#define SIDECAR_RESERVED_SIZE (4u * 1024u * 1024u)
#define SIDECAR_INNER_MAX_SIZE (1024u * 1024u)
#define SIDECAR_CONTROL_OFFSET 0x00100000u
#define SIDECAR_CONTROL_SIZE 0x00010000u
#define SIDECAR_TRACE_OFFSET (SIDECAR_CONTROL_OFFSET + 0x00001000u)
#define SIDECAR_PAGETABLES_OFFSET 0x00120000u
#define SIDECAR_PAGETABLES_SIZE 0x000C0000u
#define SIDECAR_STACK_TOP_OFFSET 0x00200000u
#define SIDECAR_STACK_SIZE 0x00010000u
#define SIDECAR_DTB_OFFSET 0x00200000u
#define SIDECAR_DTB_SIZE 0x00200000u

/* Boot trace stages. */
enum sidecar_boot_stage {
    SIDECAR_STAGE_OUTER_ENTER = 1,
    SIDECAR_STAGE_OUTER_MANIFEST_OK = 2,
    SIDECAR_STAGE_OUTER_FDT_OK = 3,
    SIDECAR_STAGE_OUTER_CPU_SELECTED = 4,
    SIDECAR_STAGE_OUTER_FDT_RELOCATED = 5,
    SIDECAR_STAGE_OUTER_INNER_COPIED = 6,
    SIDECAR_STAGE_OUTER_PSCI_STARTED = 7,
    SIDECAR_STAGE_OUTER_RESTORED = 8,
    SIDECAR_STAGE_OUTER_FAILOVER = 9,
    SIDECAR_STAGE_OUTER_FAILED = 10,
    SIDECAR_STAGE_INNER_ENTER = 20,
    SIDECAR_STAGE_INNER_MMU_OK = 21,
    SIDECAR_STAGE_INNER_GIC_OK = 22,
    SIDECAR_STAGE_INNER_ANCHORS_OK = 23,
    SIDECAR_STAGE_INNER_PROFILE_READY = 24,
    SIDECAR_STAGE_INNER_FAILED = 25,
    SIDECAR_STAGE_INNER_IDLE = 26,
    SIDECAR_STAGE_INNER_ELEVATED = 27,
};

/* SA error codes (negative values). */
enum sidecar_status {
    SIDECAR_OK = 0,
    SIDECAR_ERR_INVALID = -1,
    SIDECAR_ERR_AUTH = -2,
    SIDECAR_ERR_NONCE = -3,
    SIDECAR_ERR_UID = -4,
    SIDECAR_ERR_NOT_FOUND = -5,
    SIDECAR_ERR_USAGE = -6,
    SIDECAR_ERR_NO_PROFILE = -7,
    SIDECAR_ERR_FAULT = -8,
    SIDECAR_ERR_TIMEOUT = -9,
    SIDECAR_ERR_NOSYS = -10,
};

/* SA opcodes. */
enum sidecar_sa_opcode {
    SIDECAR_OP_PING = 1,
    SIDECAR_OP_GET_INFO = 2,
    SIDECAR_OP_GET_TRACE = 3,
    SIDECAR_OP_GET_CHALLENGE = 0x10,
    SIDECAR_OP_ELEVATE_TASK = 0x20,
};

struct sidecar_trace_entry {
    uint32_t stage;
    int32_t status;
    uint64_t detail0;
    uint64_t detail1;
    uint64_t aux;
};

struct sidecar_boot_trace {
    uint32_t magic;
    uint32_t version;
    uint32_t head;
    uint32_t failed_stage;
    int32_t last_status;
    uint32_t flags;
    uint64_t aux0;
    uint64_t aux1;
    struct sidecar_trace_entry entries[120];
    uint8_t reserved[216];
};

/* Patch manifest embedded in the boot image kernel blob. */
struct sidecar_manifest {
    uint32_t magic;
    uint32_t version;
    uint32_t size;
    uint32_t flags;

    uint64_t reserved_base;
    uint64_t reserved_size;
    uint64_t dtb_addr;

    uint32_t authorized_uid;
    uint32_t inner_size;
    uint32_t inner_crc32c;
    uint32_t outer_size;
    uint32_t outer_crc32c;
    uint32_t inner_entry_offset;
    uint32_t dtb_size;
    uint32_t dtb_crc32c;
    uint32_t reserved1;
    uint32_t reserved_pad;

    struct sidecar_kernel_profile profile;
    struct sidecar_kaslr_anchors anchors;
    uint8_t auth_key[32];
    uint32_t checksum;
    uint8_t reserved[12];
};

/* Patch-time metadata placed inside outer.bin at offset 0x40. */
struct sidecar_outer_meta {
    uint32_t magic;
    uint32_t version;
    uint32_t kernel_base_offset;
    uint32_t kernel_entry_offset;
    uint32_t original_instruction;
    uint32_t inner_offset;
    uint32_t manifest_offset;
    uint32_t flags;
};

#define SIDECAR_OUTER_META_MAGIC 0x534f4d54u /* "SOMT" */
#define SIDECAR_OUTER_META_VERSION 1u
#define SIDECAR_OUTER_META_OFFSET 0x40u
#define SIDECAR_OUTER_ENTRY_OFFSET 0x80u
#define SIDECAR_INNER_ENTRY_OFFSET 0x40u
#define SIDECAR_ARM64_HEADER_SIZE 64u
#define SIDECAR_OUTER_MAX_SIZE 0x10000u
#define SIDECAR_INNER_HEADER_IMAGE_SIZE 0x100000u
#define SIDECAR_OUTER_HEADER_IMAGE_SIZE 0x10000u

#define SIDECAR_RUNTIME_MAGIC 0x5352554eu /* "SRUN" */
#define SIDECAR_RUNTIME_VERSION 1u
#define SIDECAR_RUNTIME_FLAG_PROFILE_READY (1u << 0)
#define SIDECAR_RUNTIME_FLAG_FAILOVER (1u << 1)
#define SIDECAR_RUNTIME_STAGE_READY 1u
#define SIDECAR_RUNTIME_STAGE_FAILED 2u
#define SIDECAR_MAX_RAM_BANKS 16u

/* TIF_SECCOMP bit in thread_info.flags on arm64 GKI 5.10 - 6.18. */
#define SIDECAR_TIF_SECCOMP_BIT 11u

/* Linear-map alias used by the resident for physical memory access. */
#define SIDECAR_LINEAR_BASE 0x400000000000ull

struct sidecar_mem_bank {
    uint64_t base;
    uint64_t size;
};

struct sidecar_runtime {
    uint32_t magic;
    uint32_t version;
    uint32_t flags;
    uint32_t stage;
    uint64_t kernel_phys_base;
    uint64_t ram_base;
    uint64_t ram_size;
    uint64_t dtb_phys;
    uint32_t dtb_size;
    uint32_t ram_bank_count;
    uint64_t initrd_start;
    uint64_t initrd_end;
    uint64_t kaslr_slide;
    uint64_t runtime_text_va;
    uint64_t runtime_memstart_addr;
    uint64_t init_task_phys;
    uint64_t profile_ready;
    struct sidecar_mem_bank ram_banks[SIDECAR_MAX_RAM_BANKS];
    uint64_t reserved[4];
    struct sidecar_manifest manifest;
};

/* SA mailbox layout (one anonymous user page, mapped at SIDECAR_SA_MAILBOX_VA). */
#define SIDECAR_SA_DATA_MAX 3960u
#define SIDECAR_SA_STATE_IDLE 0u
#define SIDECAR_SA_STATE_REQUEST 1u
#define SIDECAR_SA_STATE_RESPONSE 2u

struct sidecar_sa_request {
    uint32_t magic;
    uint32_t version;
    uint32_t state;
    uint32_t opcode;
    uint32_t flags;
    int32_t pid;
    uint32_t uid;
    uint32_t reserved;
    uint64_t nonce;
    uint8_t hmac[32];
    uint64_t arg0;
    uint64_t arg1;
};

struct sidecar_sa_response {
    int32_t status;
    uint32_t data_len;
    uint64_t nonce;
    uint64_t result;
    uint32_t flags;
    uint32_t reserved;
};

struct sidecar_sa_mailbox {
    uint32_t magic;
    uint32_t version;
    uint32_t state;
    uint32_t seq;
    struct sidecar_sa_request req;
    struct sidecar_sa_response resp;
    uint8_t data[SIDECAR_SA_DATA_MAX];
};

/* Canonical HMAC input: nonce(8) || opcode(4) || pid(4) || uid(4) || flags(4) LE. */
#define SIDECAR_HMAC_INPUT_SIZE 24u

SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_trace_entry) == 32u, "trace entry size");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_boot_trace) == SIDECAR_BOOT_TRACE_SIZE,
                      "boot trace size");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_manifest) == SIDECAR_MANIFEST_SIZE,
                      "manifest size");
SIDECAR_STATIC_ASSERT(__builtin_offsetof(struct sidecar_manifest, profile) == 80u,
                      "manifest profile offset");
SIDECAR_STATIC_ASSERT(__builtin_offsetof(struct sidecar_manifest, anchors) == 336u,
                      "manifest anchors offset");
SIDECAR_STATIC_ASSERT(__builtin_offsetof(struct sidecar_manifest, checksum) == 496u,
                      "manifest checksum offset");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_runtime) == 912u,
                      "runtime control size");
SIDECAR_STATIC_ASSERT(__builtin_offsetof(struct sidecar_runtime, manifest) == 400u,
                      "runtime manifest offset");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_outer_meta) == 32u, "outer meta size");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_sa_request) == 88u, "sa request size");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_sa_response) == 32u, "sa response size");
SIDECAR_STATIC_ASSERT(sizeof(struct sidecar_sa_mailbox) == SIDECAR_SA_MAILBOX_SIZE,
                      "sa mailbox size");
SIDECAR_STATIC_ASSERT(SIDECAR_INNER_MAX_SIZE <= SIDECAR_CONTROL_OFFSET,
                      "inner image must fit before control area");
SIDECAR_STATIC_ASSERT(SIDECAR_DTB_OFFSET + SIDECAR_DTB_SIZE == SIDECAR_RESERVED_SIZE,
                      "dtb region must fill the reserved window");

#endif /* YUSU_SIDECAR_ABI_H */
