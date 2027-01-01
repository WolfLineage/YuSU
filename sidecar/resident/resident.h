/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef YUSU_SIDECAR_RESIDENT_H
#define YUSU_SIDECAR_RESIDENT_H

#include <stddef.h>
#include <stdint.h>

#include "sidecar_abi.h"

struct sidecar_sa_context {
    struct sidecar_kernel_profile profile;
    struct sidecar_kaslr_anchors anchors;
    struct sidecar_boot_trace *trace;
    uint8_t auth_key[32];
    uint32_t authorized_uid;
    uint32_t profile_ready;
    uint64_t runtime_text_va;
    uint64_t runtime_memstart_addr;
    uint64_t page_offset;
    uint64_t kernel_phys_base;
    uint64_t init_task_phys;
    uint64_t issued_nonce;
    uint64_t last_used_nonce;
};

struct sidecar_kaslr_state {
    uint64_t kernel_phys_base;
    uint64_t runtime_text_va;
    uint64_t runtime_kimage_voffset;
    uint64_t runtime_memstart_addr;
    uint64_t kaslr_slide;
    uint64_t init_task_phys;
};

/* physmem: firmware physmem.c or host test mock. */
uint64_t sidecar_phys_read64(uint64_t pa);
uint32_t sidecar_phys_read32(uint64_t pa);
void sidecar_phys_write64(uint64_t pa, uint64_t value);
void sidecar_phys_write32(uint64_t pa, uint32_t value);
int sidecar_phys_read(uint64_t pa, void *dst, uint32_t length);
int sidecar_phys_write(uint64_t pa, const void *src, uint32_t length);
int sidecar_guarded_write32(uint64_t pa, uint32_t value);
int sidecar_guarded_write64(uint64_t pa, uint64_t value);
uint64_t sidecar_linear_base(void);
int sidecar_guarded_read64(uint64_t pa, uint64_t *value_out);
int sidecar_guarded_read32(uint64_t pa, uint32_t *value_out);
int sidecar_guarded_read8(uint64_t pa, uint8_t *value_out);
int sidecar_guarded_write8(uint64_t pa, uint8_t value);

/* ARM64 page-table walker (portable, uses physmem). */
int sidecar_arm64_pt_translate(uint64_t table_pa, uint64_t va, uint32_t va_bits, uint64_t *pa_out);

/* SHA-256 / HMAC-SHA256 (portable, dependency-free). */
void sidecar_sha256(const uint8_t *data, uint32_t length, uint8_t out[32]);
void sidecar_hmac_sha256(const uint8_t *key, uint32_t key_length, const uint8_t *message,
                         uint32_t message_length, uint8_t out[32]);
int sidecar_hmac_equal(const uint8_t *left, const uint8_t *right);

/* KASLR anchors. */
int sidecar_resolve_kaslr_banks(const struct sidecar_kaslr_anchors *anchors,
                                const struct sidecar_kernel_profile *profile,
                                uint64_t hint_kernel_pa, const struct sidecar_mem_bank *banks,
                                uint32_t bank_count, uint64_t skip_base, uint64_t skip_size,
                                struct sidecar_kaslr_state *state);
int sidecar_resolve_kaslr(const struct sidecar_kaslr_anchors *anchors,
                          const struct sidecar_kernel_profile *profile, uint64_t ram_base,
                          uint64_t ram_size, struct sidecar_kaslr_state *state);
int sidecar_validate_init_task(const struct sidecar_kernel_profile *profile,
                               const struct sidecar_kaslr_state *state);

/* Credential elevation. */
int sidecar_kva_to_phys(const struct sidecar_sa_context *ctx, uint64_t kva, uint64_t *pa_out);
int sidecar_kva_to_phys_any(const struct sidecar_sa_context *ctx, uint64_t kva, uint64_t *pa_out);
int sidecar_cred_elevate(const struct sidecar_sa_context *ctx, uint64_t task_phys);

/* SA mailbox. */
void sidecar_sa_init_context(struct sidecar_sa_context *ctx,
                             const struct sidecar_manifest *manifest, uint64_t runtime_text_va,
                             uint64_t runtime_memstart_addr, uint64_t page_offset,
                             uint64_t kernel_phys_base, uint64_t init_task_phys,
                             struct sidecar_boot_trace *trace);
int sidecar_sa_handle_mailbox(struct sidecar_sa_context *ctx,
                              struct sidecar_sa_mailbox *mailbox, uint32_t peer_pid,
                              uint32_t peer_uid, uint64_t peer_task_phys);
int sidecar_sa_poll(struct sidecar_sa_context *ctx);
int sidecar_sa_find_task_by_pid(const struct sidecar_sa_context *ctx, uint32_t pid,
                                uint64_t *task_phys_out);

/* Firmware-only entry points. */
void sidecar_resident_main(uint64_t runtime_pa) __attribute__((noreturn));
int sidecar_mmu_init(uint64_t page_tables_pa, uint64_t reserved_base, uint64_t inner_code_size,
                     const struct sidecar_mem_bank *banks, uint32_t bank_count,
                     uint64_t gicd, uint64_t gicd_size, uint64_t gicr, uint64_t gicr_size);
void sidecar_mmu_enable(void);
void sidecar_gic_init(uint64_t gicd, uint64_t gicr, uint64_t gicr_size);
void sidecar_timer_set_ms(uint32_t milliseconds);
void sidecar_wait_irq(void);
uint64_t sidecar_timer_ticks(void);

#endif /* YUSU_SIDECAR_RESIDENT_H */
