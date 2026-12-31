/* SPDX-License-Identifier: GPL-2.0-only */

.macro SAVE_CONTEXT
    sub sp, sp, #272
    stp x0, x1, [sp, #0]
    stp x2, x3, [sp, #16]
    stp x4, x5, [sp, #32]
    stp x6, x7, [sp, #48]
    stp x8, x9, [sp, #64]
    stp x10, x11, [sp, #80]
    stp x12, x13, [sp, #96]
    stp x14, x15, [sp, #112]
    stp x16, x17, [sp, #128]
    stp x18, x19, [sp, #144]
    stp x20, x21, [sp, #160]
    stp x22, x23, [sp, #176]
    stp x24, x25, [sp, #192]
    stp x26, x27, [sp, #208]
    stp x28, x29, [sp, #224]
    stp x30, xzr, [sp, #240]
    mrs x0, elr_el1
    mrs x1, spsr_el1
    stp x0, x1, [sp, #256]
.endm

.macro RESTORE_CONTEXT
    ldp x0, x1, [sp, #256]
    msr elr_el1, x0
    msr spsr_el1, x1
    ldp x30, xzr, [sp, #240]
    ldp x28, x29, [sp, #224]
    ldp x26, x27, [sp, #208]
    ldp x24, x25, [sp, #192]
    ldp x22, x23, [sp, #176]
    ldp x20, x21, [sp, #160]
    ldp x18, x19, [sp, #144]
    ldp x16, x17, [sp, #128]
    ldp x14, x15, [sp, #112]
    ldp x12, x13, [sp, #96]
    ldp x10, x11, [sp, #80]
    ldp x8, x9, [sp, #64]
    ldp x6, x7, [sp, #48]
    ldp x4, x5, [sp, #32]
    ldp x2, x3, [sp, #16]
    ldp x0, x1, [sp, #0]
    add sp, sp, #272
.endm

.macro VECTOR_ENTRY target
    .balign 0x80
    b \target
.endm

    .section .text.vectors, "ax"
    .balign 0x800
    .global sidecar_vectors
sidecar_vectors:
    VECTOR_ENTRY sidecar_sync_entry
    VECTOR_ENTRY sidecar_irq_entry
    VECTOR_ENTRY sidecar_hang_entry
    VECTOR_ENTRY sidecar_hang_entry
    VECTOR_ENTRY sidecar_sync_entry
    VECTOR_ENTRY sidecar_irq_entry
    VECTOR_ENTRY sidecar_hang_entry
    VECTOR_ENTRY sidecar_hang_entry
    VECTOR_ENTRY sidecar_sync_entry
    VECTOR_ENTRY sidecar_irq_entry
    VECTOR_ENTRY sidecar_hang_entry
    VECTOR_ENTRY sidecar_hang_entry
    VECTOR_ENTRY sidecar_sync_entry
    VECTOR_ENTRY sidecar_irq_entry
    VECTOR_ENTRY sidecar_hang_entry
    VECTOR_ENTRY sidecar_hang_entry

sidecar_sync_entry:
    SAVE_CONTEXT
    mrs x0, esr_el1
    mrs x1, elr_el1
    mrs x2, far_el1
    bl sidecar_sync_handler
    str x0, [sp, #256]
    RESTORE_CONTEXT
    eret

sidecar_irq_entry:
    SAVE_CONTEXT
    bl sidecar_irq_handler
    RESTORE_CONTEXT
    eret

sidecar_hang_entry:
1:
    wfi
    b 1b

    .section .data.vectors, "aw"
    .balign 8
    .global sidecar_fault_recover_pc
sidecar_fault_recover_pc:
    .quad 0

    .section .text.guard, "ax"
    .balign 16
    .global sidecar_guarded_read64
    .type sidecar_guarded_read64, %function
sidecar_guarded_read64:
    adrp x2, sidecar_fault_recover_pc
    add x2, x2, :lo12:sidecar_fault_recover_pc
    adr x3, 1f
    str x3, [x2]
    movz x4, #0x4000, lsl #32
    add x0, x0, x4
    ldr x4, [x0]
    str x4, [x1]
    str xzr, [x2]
    mov x0, #0
    ret
1:
    str xzr, [x2]
    mov x0, #-1
    ret
    .size sidecar_guarded_read64, . - sidecar_guarded_read64

    .balign 16
    .global sidecar_guarded_read32
    .type sidecar_guarded_read32, %function
sidecar_guarded_read32:
    adrp x2, sidecar_fault_recover_pc
    add x2, x2, :lo12:sidecar_fault_recover_pc
    adr x3, 1f
    str x3, [x2]
    movz x4, #0x4000, lsl #32
    add x0, x0, x4
    ldr w4, [x0]
    str w4, [x1]
    str xzr, [x2]
    mov x0, #0
    ret
1:
    str xzr, [x2]
    mov x0, #-1
    ret
    .size sidecar_guarded_read32, . - sidecar_guarded_read32

    .balign 16
    .global sidecar_guarded_read8
    .type sidecar_guarded_read8, %function
sidecar_guarded_read8:
    adrp x2, sidecar_fault_recover_pc
    add x2, x2, :lo12:sidecar_fault_recover_pc
    adr x3, 1f
    str x3, [x2]
    movz x4, #0x4000, lsl #32
    add x0, x0, x4
    ldrb w4, [x0]
    strb w4, [x1]
    str xzr, [x2]
    mov x0, #0
    ret
1:
    str xzr, [x2]
    mov x0, #-1
    ret
    .size sidecar_guarded_read8, . - sidecar_guarded_read8

    .balign 16
    .global sidecar_guarded_write8
    .type sidecar_guarded_write8, %function
sidecar_guarded_write8:
    adrp x2, sidecar_fault_recover_pc
    add x2, x2, :lo12:sidecar_fault_recover_pc
    adr x3, 1f
    str x3, [x2]
    movz x4, #0x4000, lsl #32
    add x0, x0, x4
    strb w1, [x0]
    dsb ishst
    str xzr, [x2]
    mov x0, #0
    ret
1:
    str xzr, [x2]
    mov x0, #-1
    ret
    .size sidecar_guarded_write8, . - sidecar_guarded_write8

    .balign 16
    .global sidecar_guarded_write64
    .type sidecar_guarded_write64, %function
sidecar_guarded_write64:
    adrp x2, sidecar_fault_recover_pc
    add x2, x2, :lo12:sidecar_fault_recover_pc
    adr x3, 1f
    str x3, [x2]
    movz x4, #0x4000, lsl #32
    add x0, x0, x4
    str x1, [x0]
    dsb ishst
    str xzr, [x2]
    mov x0, #0
    ret
1:
    str xzr, [x2]
    mov x0, #-1
    ret
    .size sidecar_guarded_write64, . - sidecar_guarded_write64

    .balign 16
    .global sidecar_guarded_write32
    .type sidecar_guarded_write32, %function
sidecar_guarded_write32:
    adrp x2, sidecar_fault_recover_pc
    add x2, x2, :lo12:sidecar_fault_recover_pc
    adr x3, 1f
    str x3, [x2]
    movz x4, #0x4000, lsl #32
    add x0, x0, x4
    str w1, [x0]
    dsb ishst
    str xzr, [x2]
    mov x0, #0
    ret
1:
    str xzr, [x2]
    mov x0, #-1
    ret
    .size sidecar_guarded_write32, . - sidecar_guarded_write32
    .ltorg
