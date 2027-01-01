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
    __asm__ volatile("msr daifset, #0xf\n"
                     "dsb sy\n"
                     "isb\n"
                     "br %4"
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
                    uint64_t detail0, uint64_t detail1) {
    if (ctx->trace)
        sidecar_trace_log(ctx->trace, stage, status, detail0, detail1);
    if (ctx->trace)
        sidecar_trace_log(ctx->trace, SIDECAR_STAGE_OUTER_FAILOVER, 0, stage, (uint64_t)status);
    sidecar_restore_kernel_entry(ctx);
    if (ctx->trace)
        sidecar_trace_log(ctx->trace, SIDECAR_STAGE_OUTER_RESTORED, 0, 1, 0);
    sidecar_jump_kernel(ctx->kernel_base + ctx->meta->kernel_entry_offset, ctx->boot_x0,
                        ctx->boot_x1, ctx->boot_x2, ctx->boot_x3);
}

static struct sidecar_boot_trace *sidecar_outer_trace(const struct sidecar_manifest *manifest) {
    uint64_t base = manifest->reserved_base;
    if ((base & ((2u * 1024u * 1024u) - 1u)) != 0 || base < 0x40000000ull ||
        base >= (1ull << 44))
        return NULL;
    return (struct sidecar_boot_trace *)(base + SIDECAR_TRACE_OFFSET);
}

static int sidecar_ranges_overlap(uint64_t left_base, uint64_t left_size, uint64_t right_base,
                                  uint64_t right_size) {
    if (left_size == 0 || right_size == 0)
        return 0;
    uint64_t left_end = left_base + left_size;
    uint64_t right_end = right_base + right_size;
    if (left_end < left_base || right_end < right_base)
        return 1;
    return left_base < right_end && right_base < left_end;
}

/* Checks the manifest reservation against DTB, kernel Image, and /chosen initrd. */
static int sidecar_reserved_overlaps(const struct sidecar_runtime *rt) {
    if (!rt)
        return 1;
    uint64_t reserved_base = rt->manifest.reserved_base;
    uint64_t reserved_size = rt->manifest.reserved_size;
    if (sidecar_ranges_overlap(reserved_base, reserved_size, rt->dtb_phys, rt->dtb_size))
        return 1;
    if (sidecar_ranges_overlap(reserved_base, reserved_size, rt->kernel_phys_base,
                               rt->manifest.anchors.image_size))
        return 1;
    if (rt->initrd_end > rt->initrd_start &&
        sidecar_ranges_overlap(reserved_base, reserved_size, rt->initrd_start,
                               rt->initrd_end - rt->initrd_start))
        return 1;
    return 0;
}

static uint64_t sidecar_read_cntpct(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t value = 0;
    __asm__ volatile("isb\nmrs %0, cntpct_el0" : "=r"(value) :: "memory");
    return value;
#else
    return 0;
#endif
}

static uint64_t sidecar_read_cntfrq(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t value = 0;
    __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(value));
    return value;
#else
    return 0;
#endif
}

static int sidecar_wait_runtime_ready(volatile struct sidecar_runtime *runtime) {
    uint64_t frequency = sidecar_read_cntfrq();
    if (frequency == 0)
        frequency = 24000000ull;
    uint64_t deadline_ticks = frequency / 10ull; /* 100 ms */
    uint64_t start = sidecar_read_cntpct();
    for (;;) {
        sidecar_dcache_clean((const void *)&runtime->stage, sizeof(runtime->stage));
        uint32_t stage = runtime->stage;
        if (stage == SIDECAR_RUNTIME_STAGE_FAILED)
            return -1;
        if (stage == SIDECAR_RUNTIME_STAGE_READY)
            return 0;
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
        if (sidecar_read_cntpct() - start >= deadline_ticks)
            return -1;
#else
        (void)start;
        (void)deadline_ticks;
        return -1;
#endif
    }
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

    /* Validate manifest and memory overlap before touching boot_trace. */
    if (!sidecar_manifest_valid(manifest) || manifest->anchors.image_size == 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, manifest_pa,
                            0);
    uint64_t dtb = boot_x0;
    uint64_t dtb_capacity = SIDECAR_DTB_SIZE;
    uint32_t boot_dtb_total = 0;
    if (dtb == 0 || (dtb & 7u) != 0 ||
        sidecar_fdt_validate((const void *)dtb, dtb_capacity, &boot_dtb_total) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, dtb, 1);

    struct sidecar_runtime local_runtime;
    sidecar_memset(&local_runtime, 0, sizeof(local_runtime));
    local_runtime.magic = SIDECAR_RUNTIME_MAGIC;
    local_runtime.version = SIDECAR_RUNTIME_VERSION;
    local_runtime.kernel_phys_base = ctx.kernel_base;
    local_runtime.dtb_phys = dtb;
    local_runtime.dtb_size = boot_dtb_total;
    local_runtime.manifest = *manifest;
    struct sidecar_fdt_summary boot_summary;
    if (sidecar_fdt_summarize((const void *)dtb, dtb_capacity, &boot_summary) != 0 ||
        boot_summary.ram_bank_count <= 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, dtb, 2);
    if (boot_summary.ram_bank_count > (int)SIDECAR_MAX_RAM_BANKS)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, dtb, 2);
    local_runtime.ram_bank_count = (uint32_t)boot_summary.ram_bank_count;
    for (uint32_t i = 0; i < local_runtime.ram_bank_count; i++) {
        local_runtime.ram_banks[i].base = boot_summary.ram_banks[i].base;
        local_runtime.ram_banks[i].size = boot_summary.ram_banks[i].size;
    }
    local_runtime.ram_base = local_runtime.ram_banks[0].base;
    local_runtime.ram_size = local_runtime.ram_banks[0].size;
    if (boot_summary.has_initrd) {
        local_runtime.initrd_start = boot_summary.initrd_start;
        local_runtime.initrd_end = boot_summary.initrd_end;
    }
    if (sidecar_reserved_overlaps(&local_runtime))
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID,
                            local_runtime.manifest.reserved_base,
                            local_runtime.manifest.reserved_size);

    ctx.trace = sidecar_outer_trace(manifest);
    if (ctx.trace) {
        sidecar_trace_init(ctx.trace);
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_ENTER, 0, outer_base, boot_x0);
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_MANIFEST_OK, 0, manifest->reserved_base,
                          manifest->reserved_size);
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_FDT_OK, 0, local_runtime.ram_base,
                          local_runtime.ram_size);
    }

    struct sidecar_fdt_cpu side_cpu;
    if (sidecar_fdt_pick_side_core((const void *)dtb, dtb_capacity, &side_cpu) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_NOT_FOUND, 0, 0);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_CPU_SELECTED, 0, side_cpu.reg,
                          side_cpu.capacity);

    struct sidecar_psci_info psci;
    if (sidecar_fdt_parse_psci((const void *)dtb, dtb_capacity, &psci) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_NOSYS, 0, 0);

    uint64_t dtb_target = manifest->dtb_addr;
    uint64_t reserved_base = manifest->reserved_base;
    uint64_t reserved_size = manifest->reserved_size;
    if (boot_dtb_total > SIDECAR_DTB_SIZE)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, boot_dtb_total,
                            SIDECAR_DTB_SIZE);
    sidecar_memcpy((void *)dtb_target, (const void *)dtb, boot_dtb_total);
    if (sidecar_fdt_add_memreserve((void *)dtb_target, SIDECAR_DTB_SIZE, reserved_base,
                                   reserved_size) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, reserved_base,
                            reserved_size);
    if (sidecar_fdt_pick_side_core((const void *)dtb_target, SIDECAR_DTB_SIZE, &side_cpu) != 0 ||
        sidecar_fdt_mark_status_fail((void *)dtb_target, SIDECAR_DTB_SIZE, &side_cpu) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, side_cpu.reg,
                            1);
    uint32_t relocated_dtb_total = 0;
    if (sidecar_fdt_validate((const void *)dtb_target, SIDECAR_DTB_SIZE, &relocated_dtb_total) !=
        0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, dtb_target,
                            0);
    sidecar_dcache_clean((const void *)dtb_target, relocated_dtb_total);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_FDT_RELOCATED, 0, dtb_target,
                          relocated_dtb_total);

    uint64_t inner_src = ctx.kernel_base + ctx.meta->inner_offset;
    uint64_t inner_size = manifest->inner_size;
    if (inner_size == 0 || inner_size > SIDECAR_INNER_MAX_SIZE || inner_size > reserved_size)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, inner_size,
                            SIDECAR_INNER_MAX_SIZE);
    if (sidecar_crc32c((const void *)inner_src, (size_t)inner_size) != manifest->inner_crc32c)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, inner_src,
                            manifest->inner_crc32c);
    uint64_t inner_image_size = 0;
    if (!sidecar_arm64_image_valid((const void *)inner_src, (size_t)inner_size,
                                   &inner_image_size))
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_INVALID, inner_src,
                            inner_size);
    sidecar_memcpy((void *)reserved_base, (const void *)inner_src, (size_t)inner_size);
    sidecar_icache_sync((const void *)reserved_base, (size_t)inner_size);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_INNER_COPIED, 0, reserved_base,
                          inner_size);

    struct sidecar_runtime *runtime =
        (struct sidecar_runtime *)(reserved_base + SIDECAR_CONTROL_OFFSET);
    local_runtime.stage = 0;
    *runtime = local_runtime;
    sidecar_dcache_clean(runtime, sizeof(*runtime));
    sidecar_dcache_clean(ctx.trace, sizeof(*ctx.trace));

    long psci_rc = sidecar_psci_call(psci.use_hvc, psci.cpu_on_id, side_cpu.reg, reserved_base,
                                     (uint64_t)runtime);
    if (psci_rc != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_FAULT,
                            (uint64_t)psci_rc, side_cpu.reg);
    if (sidecar_wait_runtime_ready(runtime) != 0)
        sidecar_outer_abort(&ctx, SIDECAR_STAGE_OUTER_FAILED, SIDECAR_ERR_TIMEOUT, side_cpu.reg,
                            (uint64_t)runtime->stage);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_PSCI_STARTED, 0, side_cpu.reg,
                          reserved_base);
    sidecar_restore_kernel_entry(&ctx);
    if (ctx.trace)
        sidecar_trace_log(ctx.trace, SIDECAR_STAGE_OUTER_RESTORED, 0, 0, 0);
    sidecar_jump_kernel(ctx.kernel_base + ctx.meta->kernel_entry_offset, dtb_target, 0, 0, 0);
}
