/* SPDX-License-Identifier: GPL-2.0-only */
    .section .text.entry, "ax"
    .balign 16
    .global sidecar_inner_entry
    .type sidecar_inner_entry, %function
sidecar_inner_entry:
    .inst 0xd503245f
    msr daifset, #0xf
    mrs x0, currentel
    cmp x0, #2
    b.ne 1f
    /* EL2 -> EL1 downgrade via standard sequence. */
    mrs x1, icc_sre_el2
    orr x1, x1, #7
    msr icc_sre_el2, x1
    mrs x1, hcr_el2
    orr x1, x1, #(1u << 31)
    msr hcr_el2, x1
    mrs x1, cnthctl_el2
    orr x1, x1, #3
    msr cnthctl_el2, x1
    mrs x1, cntvoff_el2
    msr cntvoff_el2, x1
    mov x1, #0x3c5
    msr spsr_el2, x1
    eret
1:
    mov x19, x0
    adrp x1, __bss_start
    add x1, x1, :lo12:__bss_start
    adrp x2, __bss_end
    add x2, x2, :lo12:__bss_end
2:
    cmp x1, x2
    b.hs 3f
    str xzr, [x1], #8
    b 2b
3:
    msr spsel, #1
    adrp x1, sidecar_vectors
    add x1, x1, :lo12:sidecar_vectors
    msr vbar_el1, x1
    isb
    mov x2, #0x100000
    add x1, x19, x2
    bic x1, x1, #0xf
    mov sp, x1
    mov x0, x19
    bl inner_main
3:
    wfi
    b 3b
    .size sidecar_inner_entry, . - sidecar_inner_entry
    .ltorg
