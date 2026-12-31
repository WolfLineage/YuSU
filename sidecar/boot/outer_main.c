/* SPDX-License-Identifier: GPL-2.0-only */
#include <stddef.h>
#include <stdint.h>

#include "boot_common.h"
#include "fdt.h"
#include "sidecar_abi.h"

struct sidecar_outer_context {
    uint64_t outer_base;
    uint64_t kernel_base;
    struct sidecar_outer_meta *meta;
    struct sidecar_boot_trace *trace;
    uint64_t boot_x0;
    uint64_t boot_x1;
    uint64_t boot_x2;
    uint64_t boot_x3;
};

static long sidecar_psci_call(int use_hvc, uint32_t function, uint64_t arg1, uint64_t arg2,
                              uint64_t arg3) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    register uint64_t x0 __asm__("x0") = function;
    register uint64_t x1 __asm__("x1") = arg1;
    register uint64_t x2 __asm__("x2") = arg2;
    register uint64_t x3 __asm__("x3") = arg3;
    if (use_hvc) {
        __asm__ volatile("hvc #0"
                         : "+r"(x0)
                         : "r"(x1), "r"(x2), "r"(x3)
                         : "memory");
    } else {
        __asm__ volatile("smc #0"
                         : "+r"(x0)
                         : "r"(x1), "r"(x2), "r"(x3)
                         : "memory");
    }
    return (long)x0;
#else
    (void)use_hvc;
    (void)function;
    (void)arg1;
    (void)arg2;
    (void)arg3;
    return 0;
#endif
}

static void __attribute__((noreturn))
sidecar_jump_kernel(uint64_t entry, uint64_t x0, uint64_t x1, uint64_t x2, uint64_t x3) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    register uint64_t r0 __asm__("x0") = x0;
    register uint64_t r1 __asm__("x1") = x1;
    register uint64_t r2 __asm__("x2") = x2;
    register uint64_t r3 __asm__("x3") = x3;
    register uint64_t r4 __asm__("x4") = entry;
    __asm__ volatile("br %4"
                     :
                     : "r"(r0), "r"(r1), "r"(r2), "r"(r3), "r"(r4)
                     : "memory");
#endif
    for (;;) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
        __asm__ volatile("wfi");
#endif
    }
}

static void sidecar_restore_kernel_entry(struct sidecar_outer_context *ctx) {
    volatile uint32_t *entry =
        (volatile uint32_t *)(ctx->kernel_base + ctx->meta->kernel_entry_offset);
    *entry = ctx->meta->original_instruction;
    sidecar_icache_sync((const void *)entry, 4);
}

static void __attribute__((noreturn))
sidecar_outer_abort(struct sidecar_outer_context *ctx, uint32_t stage, int32_t status,
                    uint64_t detail0, uint64_t detail1, uint64_t dtb_to_pass) {
    if (ctx->trace)
        sidecar_trace_log(ctx->trace, stage, status, detail0, detail1);
    if (ctx->trace)
        sidecar_trace_log(ctx->trace, SIDECAR_STAGE_OUTER_FAILOVER, 0, stage, (uint64_t)status);
    sidecar_restore_kernel_entry(ctx);
    if (ctx->trace)
        sidecar_trace_log(ctx->trace, SIDECAR_STAGE_OUTER_RESTORED, 0, 1, 0);
    sidecar_jump_kernel(ctx->kernel_base + ctx->meta->kernel_entry_offset, dtb_to_pass,
                        ctx->boot_x1, ctx->boot_x2, ctx->boot_x3);
}

static struct sidecar_boot_trace *sidecar_outer_trace(const struct sidecar_manifest *manifest) {
    uint64_t base = manifest->reserved_base;
    if ((base & ((2u * 1024u * 1024u) - 1u)) != 0 || base < 0x40000000ull ||
        base >= (1ull << 44))
        return NULL;
    return (struct sidecar_boot_trace *)(base + SIDECAR_TRACE_OFFSET);
}

void outer_main(uint64_t outer_base, uint64_t boot_x0, uint64_t boot_x1, uint64_t boot_x2,
                uint64_t boot_x3) {
    struct sidecar_outer_context ctx;
    sidecar_memset(&ctx, 0, sizeof(ctx));
    ctx.outer_base = outer_base;
    ctx.boot_x0 = boot_x0;
    ctx.boot_x1 = boot_x1;
    ctx.boot_x2 = boot_x2;
    ctx.boot_x3 = boot_x3;
    ctx.meta = (struct sidecar_outer_meta *)(outer_base + SIDECAR_OUTER_META_OFFSET);
    if (ctx.meta->magic != SIDECAR_OUTER_META_MAGIC ||
        ctx.meta->version != SIDECAR_OUTER_META_VERSION)
        for (;;) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
            __asm__ volatile("wfi");
#endif
        }
    ctx.kernel_base = outer_base - ctx.meta->kernel_base_offset;
    uint64_t manifest_pa = ctx.kernel_base + ctx.meta->manifest_offset;
    struct sidecar_manifest *manifest = (struct sidecar_manifest *)manifest_pa;
    ctx.trace = sidecar_outer_trace(manifest);
    if (ctx.trace) {
        sidecar_trace_init(ctx.trace);
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_ENTER, 0, outer_base, boot_x0);
    }

    if (!sidecar_manifest_valid(manifest))
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, manifest_pa,
                            0, boot_x0);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_MANIFEST_OK, 0, manifest->reserved_base,
                          manifest->reserved_size);

    uint64_t dtb = boot_x0;
    uint64_t dtb_capacity = 2u * 1024u * 1024u;
    if (dtb == 0 || (dtb & 7u) != 0 || sidecar_fdt_validate((const void *)dtb, dtb_capacity, NULL) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, dtb, 1, boot_x0);
    uint64_t ram_base = 0, ram_size = 0;
    if (sidecar_fdt_find_memory((const void *)dtb, dtb_capacity, &ram_base, &ram_size) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, dtb, 2, boot_x0);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_FDT_OK, 0, ram_base, ram_size);

    struct sidecar_fdt_cpu side_cpu;
    if (sidecar_fdt_pick_side_core((const void *)dtb, dtb_capacity, &side_cpu) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_NOT_FOUND, 0, 0,
                            boot_x0);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_CPU_SELECTED, 0, side_cpu.reg,
                          side_cpu.capacity);

    struct sidecar_psci_info psci;
    if (sidecar_fdt_parse_psci((const void *)dtb, dtb_capacity, &psci) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_NOSYS, 0, 0, boot_x0);

    uint64_t dtb_target = manifest->dtb_addr;
    uint64_t reserved_base = manifest->reserved_base;
    uint64_t reserved_size = manifest->reserved_size;
    uint32_t dtb_total = 0;
    if (sidecar_fdt_validate((const void *)dtb, dtb_capacity, &dtb_total) != 0 ||
        dtb_total > SIDECAR_DTB_SIZE)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, dtb_total,
                            SIDECAR_DTB_SIZE, boot_x0);
    sidecar_memcpy((void *)dtb_target, (const void *)dtb, dtb_total);
    if (sidecar_fdt_add_memreserve((void *)dtb_target, SIDECAR_DTB_SIZE, reserved_base,
                                   reserved_size) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, reserved_base,
                            reserved_size, boot_x0);
    if (sidecar_fdt_pick_side_core((const void *)dtb_target, SIDECAR_DTB_SIZE, &side_cpu) != 0 ||
        sidecar_fdt_mark_status_fail((void *)dtb_target, SIDECAR_DTB_SIZE, &side_cpu) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, side_cpu.reg,
                            1, boot_x0);
    sidecar_dcache_clean((const void *)dtb_target, dtb_total + 32u);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_FDT_RELOCATED, 0, dtb_target, dtb_total);

    uint64_t inner_src = ctx.kernel_base + ctx.meta->inner_offset;
    uint64_t inner_size = manifest->inner_size;
    if (inner_size == 0 || inner_size > SIDECAR_INNER_MAX_SIZE ||
        inner_size > reserved_size)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, inner_size,
                            SIDECAR_INNER_MAX_SIZE, dtb_target);
    if (sidecar_crc32c((const void *)inner_src, (size_t)inner_size) != manifest->inner_crc32c)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, inner_src,
                            manifest->inner_crc32c, dtb_target);
    uint64_t inner_image_size = 0;
    if (!sidecar_arm64_image_valid((const void *)inner_src, (size_t)inner_size, &inner_image_size))
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, inner_src,
                            inner_size, dtb_target);
    sidecar_memcpy((void *)reserved_base, (const void *)inner_src, (size_t)inner_size);
    sidecar_icache_sync((const void *)reserved_base, (size_t)inner_size);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_INNER_COPIED, 0, reserved_base,
                          inner_size);

    struct sidecar_runtime *runtime =
        (struct sidecar_runtime *)(reserved_base + SIDECAR_CONTROL_OFFSET);
    sidecar_memset(runtime, 0, sizeof(*runtime));
    runtime->magic = SIDECAR_RUNTIME_MAGIC;
    runtime->version = SIDECAR_RUNTIME_VERSION;
    runtime->kernel_phys_base = ctx.kernel_base;
    runtime->ram_base = ram_base;
    runtime->ram_size = ram_size;
    runtime->manifest = *manifest;
    sidecar_dcache_clean(runtime, sizeof(*runtime));
    sidecar_dcache_clean(ctx.trace, sizeof(*ctx.trace));

    long psci_rc = sidecar_psci_call(psci.use_hvc, psci.cpu_on_id, side_cpu.reg, reserved_base,
                                     (uint64_t)runtime);
    if (psci_rc != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_FAULT, (uint64_t)psci_rc,
                            side_cpu.reg, dtb_target);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_PSCI_STARTED, 0, side_cpu.reg,
                          reserved_base);
    sidecar_restore_kernel_entry(&ctx);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_RESTORED, 0, 0, 0);
    sidecar_jump_kernel(ctx.kernel_base + ctx.meta->kernel_entry_offset, dtb_target,
                        ctx.boot_x1, ctx.boot_x2, ctx.boot_x3);
}
