/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"
#include "boot_common.h"
#include "fdt.h"

extern volatile uint64_t sidecar_fault_recover_pc;

static void __attribute__((noreturn)) sidecar_wfi_halt(void) {
    for (;;) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
        __asm__ volatile("wfi");
#else
        __asm__ volatile("" ::: "memory");
#endif
    }
}

uint64_t sidecar_sync_handler(uint64_t esr, uint64_t elr, uint64_t far) {
    (void)esr;
    (void)elr;
    (void)far;
    uint64_t recover = sidecar_fault_recover_pc;
    if (recover != 0) {
        sidecar_fault_recover_pc = 0;
        return recover;
    }
    sidecar_wfi_halt();
}

static void __attribute__((noreturn))
sidecar_runtime_fail(struct sidecar_runtime *runtime, struct sidecar_boot_trace *trace,
                     int32_t status, uint64_t detail0, uint64_t detail1) {
    sidecar_trace_log(trace, SIDECAR_STAGE_INNER_FAILED, status, detail0, detail1);
    runtime->stage = SIDECAR_RUNTIME_STAGE_FAILED;
    sidecar_dcache_clean(&runtime->stage, 64u);
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    __asm__ volatile("dsb sy" ::: "memory");
#endif
    sidecar_wfi_halt();
}

static void sidecar_install_profile(struct sidecar_sa_context *context,
                                    struct sidecar_runtime *runtime,
                                    const struct sidecar_kaslr_state *kaslr,
                                    struct sidecar_boot_trace *trace) {
    runtime->kernel_phys_base = kaslr->kernel_phys_base;
    runtime->kaslr_slide = kaslr->kaslr_slide;
    runtime->runtime_text_va = kaslr->runtime_text_va;
    runtime->runtime_memstart_addr = kaslr->runtime_memstart_addr;
    runtime->init_task_phys = kaslr->init_task_phys;
    sidecar_trace_log(trace, SIDECAR_STAGE_INNER_ANCHORS_OK, 0, kaslr->kernel_phys_base,
                      kaslr->kaslr_slide);
    sidecar_sa_init_context(context, &runtime->manifest, kaslr->runtime_text_va,
                            kaslr->runtime_memstart_addr, runtime->manifest.anchors.page_offset,
                            kaslr->kernel_phys_base, kaslr->init_task_phys, trace);
    context->profile_ready = 1;
    runtime->profile_ready = 1;
    runtime->flags |= SIDECAR_RUNTIME_FLAG_PROFILE_READY;
    sidecar_trace_log(trace, SIDECAR_STAGE_INNER_PROFILE_READY, 0, kaslr->init_task_phys, 0);
    sidecar_dcache_clean(runtime, sizeof(*runtime));
}

void sidecar_resident_main(uint64_t runtime_pa) {
    struct sidecar_runtime *runtime = (struct sidecar_runtime *)runtime_pa;
    uint64_t reserved_base = runtime_pa - SIDECAR_CONTROL_OFFSET;
    struct sidecar_boot_trace *trace =
        (struct sidecar_boot_trace *)(reserved_base + SIDECAR_TRACE_OFFSET);
    if (trace->magic != SIDECAR_BOOT_TRACE_MAGIC)
        sidecar_trace_init(trace);
    if (runtime->magic != SIDECAR_RUNTIME_MAGIC || runtime->version != SIDECAR_RUNTIME_VERSION)
        sidecar_runtime_fail(runtime, trace, SIDECAR_ERR_INVALID, runtime->magic, runtime->version);
    sidecar_trace_log(trace, SIDECAR_STAGE_INNER_ENTER, 0, runtime_pa, reserved_base);

    uint64_t ram_base = runtime->ram_base;
    uint64_t ram_size = runtime->ram_size;
    struct sidecar_mem_bank banks[SIDECAR_MAX_RAM_BANKS];
    uint32_t bank_count = runtime->ram_bank_count;
    if (bank_count == 0) {
        banks[0].base = ram_base;
        banks[0].size = ram_size;
        bank_count = 1;
    } else {
        if (bank_count > SIDECAR_MAX_RAM_BANKS)
            bank_count = SIDECAR_MAX_RAM_BANKS;
        sidecar_memcpy(banks, runtime->ram_banks, bank_count * sizeof(banks[0]));
    }
    if (bank_count > 0) {
        ram_base = banks[0].base;
        ram_size = banks[0].size;
    }
    uint64_t gicd_base = 0, gicd_size = 0, gicr_base = 0, gicr_size = 0;
    const void *dtb = (const void *)runtime->manifest.dtb_addr;
    if (sidecar_fdt_find_gic(dtb, SIDECAR_DTB_SIZE, &gicd_base, &gicd_size, &gicr_base,
                             &gicr_size) != 0)
        sidecar_runtime_fail(runtime, trace, SIDECAR_ERR_INVALID, 0, 0);

    if (sidecar_mmu_init(reserved_base + SIDECAR_PAGETABLES_OFFSET, reserved_base, 0x20000ull,
                         banks, bank_count, gicd_base, gicd_size, gicr_base, gicr_size) != 0)
        sidecar_runtime_fail(runtime, trace, SIDECAR_ERR_FAULT, 0, 1);
    sidecar_mmu_enable();
    sidecar_trace_log(trace, SIDECAR_STAGE_INNER_MMU_OK, 0, ram_base, ram_size);

    sidecar_gic_init(gicd_base, gicr_base, gicr_size);
    sidecar_timer_set_ms(250);
    sidecar_trace_log(trace, SIDECAR_STAGE_INNER_GIC_OK, 0, gicd_base, gicr_base);
    runtime->stage = SIDECAR_RUNTIME_STAGE_READY;
    sidecar_dcache_clean(&runtime->stage, 64u);
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    __asm__ volatile("dsb sy" ::: "memory");
#endif

    struct sidecar_sa_context context;
    sidecar_memset(&context, 0, sizeof(context));
    struct sidecar_kaslr_state kaslr;
    int logged_failure = 0;
    uint32_t active_ticks = 0;
    for (;;) {
        if (!context.profile_ready) {
            int rc = sidecar_resolve_kaslr_banks(
                &runtime->manifest.anchors, &runtime->manifest.profile,
                runtime->kernel_phys_base, banks, bank_count, reserved_base,
                runtime->manifest.reserved_size, &kaslr);
            if (rc == SIDECAR_OK) {
                sidecar_install_profile(&context, runtime, &kaslr, trace);
            } else if (!logged_failure) {
                sidecar_trace_log(trace, SIDECAR_STAGE_INNER_FAILED, rc, 0, 2);
                logged_failure = 1;
            }
        }
        int handled = sidecar_sa_poll(&context);
        if (handled)
            active_ticks = 64;
        if (active_ticks > 0) {
            sidecar_timer_set_ms(1);
            active_ticks--;
        } else {
            sidecar_timer_set_ms(250);
        }
        sidecar_wait_irq();
    }
}
