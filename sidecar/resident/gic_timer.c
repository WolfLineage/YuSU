/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"

static volatile uint32_t *g_gicr_sgi;
static volatile uint64_t g_timer_frequency;
static volatile uint64_t g_ticks;
static volatile uint32_t g_irq_seen;

static inline uint64_t read_mpidr(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t value;
    __asm__ volatile("mrs %0, mpidr_el1" : "=r"(value));
    return value;
#else
    return 0;
#endif
}

static inline uint32_t mmio_read32_pa(uint64_t address) {
    return *(volatile uint32_t *)address;
}

static inline void mmio_write32(volatile uint32_t *base, uint32_t byte_offset, uint32_t value) {
    base[byte_offset / 4u] = value;
}

static inline void mmio_write32_pa(uint64_t address, uint32_t value) {
    *(volatile uint32_t *)address = value;
}

static inline uint64_t mmio_read64(uint64_t address) {
    return *(volatile uint64_t *)address;
}

void sidecar_gic_init(uint64_t gicd_pa, uint64_t gicr_pa, uint64_t gicr_size) {
    (void)gicd_pa; /* Shared GICD_CTLR is owned by Linux; only per-core GICR is touched. */
    uint64_t mpidr = read_mpidr();
    uint64_t affinity = (mpidr & 0xffull) | ((mpidr >> 8) & 0xffull) << 8 |
                        ((mpidr >> 16) & 0xffull) << 16 | ((mpidr >> 32) & 0xffull) << 24;
    uint64_t rd_base = gicr_pa;
    uint64_t limit = gicr_size == 0 ? 0x20000ull : gicr_size;
    uint64_t offset = 0;
    while (offset + 0x20000ull <= limit) {
        uint64_t typer = mmio_read64(gicr_pa + offset + 8u);
        uint64_t stride = (typer & (1ull << 1)) != 0 ? 0x40000ull : 0x20000ull;
        if (((typer >> 32) & 0xffffffffull) == affinity) {
            rd_base = gicr_pa + offset;
            break;
        }
        if ((typer & (1ull << 4)) != 0)
            break;
        offset += stride;
    }

    /* Wake this redistributor: clear ProcessorSleep, wait until ChildrenAsleep clears. */
    uint64_t waker_addr = rd_base + 0x14u;
    uint32_t waker = mmio_read32_pa(waker_addr);
    mmio_write32_pa(waker_addr, waker & ~(1u << 1));
    __asm__ volatile("dsb sy" ::: "memory");
    for (uint32_t spin = 0; spin < 1000000u; spin++) {
        if ((mmio_read32_pa(waker_addr) & (1u << 2)) == 0)
            break;
        __asm__ volatile("yield" ::: "memory");
    }

    g_gicr_sgi = (volatile uint32_t *)(rd_base + 0x10000ull);
    /* Clear stale per-core SGI/PPI state. */
    mmio_write32(g_gicr_sgi, 0x180u, 0xffffffffu); /* GICR_ICENABLER0 */
    mmio_write32(g_gicr_sgi, 0x280u, 0xffffffffu); /* GICR_ICPENDR0 */
    mmio_write32(g_gicr_sgi, 0x380u, 0xffffffffu); /* GICR_ICACTIVER0 */
    mmio_write32(g_gicr_sgi, 0x80u, 0xffffffffu);  /* GICR_IGROUPR0: group 1 */
    /* 32-bit RMW priority for PPI 30. */
    uint32_t prio_index = 30u & ~3u;
    volatile uint32_t *prio_word = (volatile uint32_t *)((uint64_t)g_gicr_sgi + 0x400u + prio_index);
    uint32_t prio = *prio_word;
    uint32_t shift = (30u & 3u) * 8u;
    prio = (prio & ~(0xffu << shift)) | (0x80u << shift);
    *prio_word = prio;
    /* GICR_ICFGR1: PPI 30 level-sensitive (bit 2*(30-16)=28 cleared), 32-bit RMW. */
    volatile uint32_t *cfg_word = (volatile uint32_t *)((uint64_t)g_gicr_sgi + 0xc04u);
    *cfg_word = *cfg_word & ~(1u << 28);
    mmio_write32(g_gicr_sgi, 0x100u, 1u << 30); /* GICR_ISENABLER0 */
    __asm__ volatile("dsb sy\nisb" ::: "memory");
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t sre = 7ull;
    __asm__ volatile("msr icc_sre_el1, %0\nisb" ::"r"(sre) : "memory");
    __asm__ volatile("msr icc_ctlr_el1, xzr\nisb" ::: "memory");
    __asm__ volatile("msr icc_pmr_el1, %0" ::"r"(0xffull));
    __asm__ volatile("msr icc_bpr1_el1, %0" ::"r"(0ull));
    __asm__ volatile("msr icc_igrpen1_el1, %0" ::"r"(1ull));
    __asm__ volatile("isb\nmsr daifclr, #2\nisb" ::: "memory");
#endif
}

void sidecar_timer_set_ms(uint32_t milliseconds) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    if (g_timer_frequency == 0) {
        uint64_t frequency = 0;
        __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(frequency));
        g_timer_frequency = frequency;
    }
    uint64_t ticks = (g_timer_frequency / 1000ull) * milliseconds;
    if (ticks == 0)
        ticks = 1;
    __asm__ volatile("msr cntp_tval_el0, %0" ::"r"(ticks));
    __asm__ volatile("msr cntp_ctl_el0, %0" ::"r"(1ull));
    __asm__ volatile("isb" ::: "memory");
#else
    (void)milliseconds;
#endif
}

void sidecar_irq_handler(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    uint64_t iar = 0;
    __asm__ volatile("mrs %0, icc_iar1_el1" : "=r"(iar));
    uint32_t intid = (uint32_t)(iar & 0xffffffull);
    if (intid < 1020u) {
        if (intid == 30u) {
            g_ticks++;
            g_irq_seen = 1;
            __asm__ volatile("msr cntp_ctl_el0, %0" ::"r"(0ull));
        }
        __asm__ volatile("msr icc_eoir1_el1, %0" ::"r"(iar));
        __asm__ volatile("dsb sy" ::: "memory");
    }
#endif
}

void sidecar_wait_irq(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    while (!g_irq_seen)
        __asm__ volatile("wfi");
    g_irq_seen = 0;
#endif
}

uint64_t sidecar_timer_ticks(void) {
    return g_ticks;
}
