/* SPDX-License-Identifier: GPL-2.0-only */
    .section .outer_header, "ax"
    .global _outer_head
_outer_head:
    b outer_entry
    nop
    .quad 0
    .quad 0x10000
    .quad 0
    .quad 0
    .quad 0
    .quad 0
    .word 0x644d5241
    .word 0
    .balign 64

    .section .outer_meta, "aw"
    .global sidecar_outer_meta
sidecar_outer_meta:
    .space 32

    .section .text.outer_entry, "ax"
    .balign 16
    .global outer_entry
    .type outer_entry, %function
outer_entry:
    .inst 0xd503245f
    bti c
    adrp x23, outer_entry
    sub x23, x23, #0x80
    mov x19, x0
    mov x20, x1
    mov x21, x2
    mov x22, x3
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
    msr spsel, #1
    adrp x9, __boot_stack_top
    add x9, x9, :lo12:__boot_stack_top
    mov sp, x9
    mov x0, x23
    mov x1, x19
    mov x2, x20
    mov x3, x21
    mov x4, x22
    bl outer_main
3:
    wfi
    b 3b
    .size outer_entry, . - outer_entry
    .ltorg
