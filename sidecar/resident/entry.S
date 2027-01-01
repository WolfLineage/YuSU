/* SPDX-License-Identifier: GPL-2.0-only */
    .section .text.entry, "ax"
    .balign 16
    .global sidecar_inner_entry
    .type sidecar_inner_entry, %function
sidecar_inner_entry:
    .inst 0xd503245f
    msr daifset, #0xf
    mov x19, x0
    mrs x9, CurrentEL
    cmp x9, #0x8
    b.ne 1f
    /* EL2 -> EL1 downgrade (AArch64 EL1h, DAIF masked). */
    mrs x9, icc_sre_el2
    mov x10, #9
    orr x9, x9, x10
    msr icc_sre_el2, x9
    isb
    mov x9, #(1 << 31)
    msr hcr_el2, x9
    mrs x9, cptr_el2
    bic x9, x9, #(1 << 10)
    msr cptr_el2, x9
    mov x9, #3
    msr cnthctl_el2, x9
    msr cntvoff_el2, xzr
    adr x9, 1f
    msr elr_el2, x9
    mov x9, #0x3c5
    msr spsr_el2, x9
    isb
    eret
1:
    msr spsel, #1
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
4:
    wfi
    b 4b
    .size sidecar_inner_entry, . - sidecar_inner_entry
    .ltorg
