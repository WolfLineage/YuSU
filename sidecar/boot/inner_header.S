/* SPDX-License-Identifier: GPL-2.0-only */
    .section .inner_header, "ax"
    .global _inner_head
_inner_head:
    b sidecar_inner_entry
    nop
    .quad 0
    .quad 0x100000
    .quad 0
    .quad 0
    .quad 0
    .quad 0
    .word 0x644d5241
    .word 0
    .balign 64
