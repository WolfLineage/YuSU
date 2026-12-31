/* SPDX-License-Identifier: GPL-2.0-only */
    .section .text.entry, "ax"
    .balign 16
    .global sidecar_inner_entry
    .type sidecar_inner_entry, %function
sidecar_inner_entry:
    .inst 0xd503245f
    mov x19, x0
    adrp x1, __bss_start
    add x1, x1, :lo12:__bss_start
    adrp x2, __bss_end
    add x2, x2, :lo12:__bss_end
1:
    cmp x1, x2
    b.hs 2f
    str xzr, [x1], #8
    b 1b
2:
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
