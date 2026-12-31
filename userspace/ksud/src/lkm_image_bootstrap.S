/* SPDX-License-Identifier: GPL-2.0-only */

/*
 * Minimal ARM64 bootstrap linked directly into a caller-provided kernel text
 * cave. All ksu_ext_* and ksu_* absolute symbols are supplied by the offline
 * injector. Relative branches/ADRP references remain valid after KASLR. The
 * appended capsule is read through the linear map, not through the kernel image
 * mapping, because it lives beyond the link-time _end.
 */

/*
 * Capsule header layout (see lkm_image.rs CAPSULE_* constants):
 *   0   magic            8   version u32       12  header_size u32
 *   16  capsule_size     24  module_offset     32  module_size
 *   40  fixup_offset     48  fixup_count       56  flags
 *   64  module sha256[32] 96 args_offset       104 args_size
 *   112 crc32c u32       116 diag last_stage   120 diag status i32
 *   124 reserved (zero)
 */
.equ KSU_STAGE_BAD_MAGIC, 1
.equ KSU_STAGE_BAD_VERSION, 2
.equ KSU_STAGE_BAD_HEADER, 3
.equ KSU_STAGE_CRC_MISMATCH, 4
.equ KSU_STAGE_VMALLOC_FAILED, 5
.equ KSU_STAGE_LOAD_MODULE_FAILED, 6
.equ KSU_STAGE_LOAD_MODULE_DONE, 7

.macro ksu_fail stage, status
    mov w24, #\stage
    mov w25, #\status
    b .Lbootstrap_fail
.endm

/*
 * capsule_phys = __pa_symbol(_text) + capsule_image_offset
 * capsule_virt = (capsule_phys - memstart_addr) | PAGE_OFFSET
 */
.macro ksu_capsule_virt dst, tmp
    adrp \dst, ksu_image_base
    add \dst, \dst, :lo12:ksu_image_base
    adrp \tmp, ksu_ext_kimage_voffset
    add \tmp, \tmp, :lo12:ksu_ext_kimage_voffset
    ldr \tmp, [\tmp]
    sub \dst, \dst, \tmp
    ldr \tmp, =ksu_capsule_image_offset
    add \dst, \dst, \tmp
    adrp \tmp, ksu_ext_memstart_addr
    add \tmp, \tmp, :lo12:ksu_ext_memstart_addr
    ldr \tmp, [\tmp]
    sub \dst, \dst, \tmp
    ldr \tmp, =ksu_page_offset
    orr \dst, \dst, \tmp
.endm

    .section .text.ksu_bootstrap, "ax"
    .balign 16
    .global ksu_bootstrap
    .type ksu_bootstrap, %function
ksu_bootstrap:
    /* BTI c, encoded as HINT on CPUs without BTI. */
    .inst 0xd503245f
    stp x29, x30, [sp, #-16]!
    mov x29, sp
    stp x19, x20, [sp, #-16]!
    stp x21, x22, [sp, #-16]!
    stp x23, x24, [sp, #-16]!
    stp x25, x26, [sp, #-16]!

    /* Preserve the original kernel_init() call first. */
    bl ksu_ext_async_synchronize_full

    ksu_capsule_virt x23, x8

    /* Reject a missing/truncated/wrong capsule before touching its module. */
    ldr x8, [x23, #0]
    ldr x9, =ksu_capsule_magic
    cmp x8, x9
    b.eq .Lmagic_ok
    ksu_fail KSU_STAGE_BAD_MAGIC, 0
.Lmagic_ok:
    ldr w8, [x23, #8]
    ldr w9, =ksu_capsule_version
    cmp w8, w9
    b.eq .Lversion_ok
    ksu_fail KSU_STAGE_BAD_VERSION, 0
.Lversion_ok:
    ldr w8, [x23, #12]
    ldr w9, =ksu_capsule_header_size
    cmp w8, w9
    b.eq .Lheader_size_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Lheader_size_ok:
    ldr x8, [x23, #16]
    ldr x9, =ksu_capsule_size
    cmp x8, x9
    b.eq .Lcapsule_size_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Lcapsule_size_ok:
    ldr x8, [x23, #24]
    ldr x9, =ksu_module_capsule_offset
    cmp x8, x9
    b.eq .Lmodule_offset_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Lmodule_offset_ok:
    ldr x8, [x23, #32]
    ldr x9, =ksu_module_size
    cmp x8, x9
    b.eq .Lmodule_size_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Lmodule_size_ok:
    ldr x8, [x23, #40]
    ldr x9, =ksu_fixup_capsule_offset
    cmp x8, x9
    b.eq .Lfixup_offset_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Lfixup_offset_ok:
    ldr x8, [x23, #48]
    ldr x9, =ksu_fixup_count
    cmp x8, x9
    b.eq .Lfixup_count_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Lfixup_count_ok:
    ldr x8, [x23, #96]
    ldr x9, =ksu_args_capsule_offset
    cmp x8, x9
    b.eq .Largs_offset_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Largs_offset_ok:
    ldr x8, [x23, #104]
    ldr x9, =ksu_args_size
    cmp x8, x9
    b.eq .Largs_size_ok
    ksu_fail KSU_STAGE_BAD_HEADER, 0
.Largs_size_ok:

    /* CRC32C over fixed metadata [0,112) and payload [128,capsule_size). */
    movn w0, #0
    mov x1, x23
    mov w2, #112
    bl .Lksu_crc32c_update
    ldr x3, =ksu_capsule_header_size
    add x1, x23, x3
    ldr x2, =ksu_capsule_size
    sub x2, x2, x3
    bl .Lksu_crc32c_update
    mvn w0, w0
    ldr w9, =ksu_capsule_crc32c
    cmp w0, w9
    b.eq .Lcrc_ok
    ksu_fail KSU_STAGE_CRC_MISMATCH, 0
.Lcrc_ok:

    /* load_module() owns and vfree()s this temporary copy. */
    ldr x0, =ksu_module_size
    bl ksu_ext_vmalloc
    cbnz x0, .Lvmalloc_ok
    movn w25, #11
    mov w24, #KSU_STAGE_VMALLOC_FAILED
    b .Lbootstrap_fail
.Lvmalloc_ok:
    // x19: vmalloc-ed ksu module
    mov x19, x0

    ldr x8, =ksu_module_capsule_offset
    add x1, x23, x8
    ldr x2, =ksu_module_size
    bl ksu_ext_memcpy

    /* Apply compact { Elf64_Sym file offset, kernel image offset } fixups. */
    ldr x8, =ksu_fixup_capsule_offset
    add x20, x23, x8
    ldr x21, =ksu_fixup_count
    adrp x22, ksu_image_base
    add x22, x22, :lo12:ksu_image_base
    cbz x21, .Lfixups_done
.Lfixup_loop:
    ldr w8, [x20]
    ldr x9, [x20, #8]
    add x10, x19, x8
    mov w11, #0xfff1              /* SHN_ABS */
    strh w11, [x10, #6]           /* Elf64_Sym.st_shndx */
    add x9, x22, x9
    str x9, [x10, #8]             /* Elf64_Sym.st_value */
    add x20, x20, #16
    subs x21, x21, #1
    b.ne .Lfixup_loop
.Lfixups_done:

    /* Oversized, zeroed target_load_info storage; only hdr/len are seeded. */
    ldr x20, =ksu_load_info_size
    sub sp, sp, x20
    mov x21, sp
    mov x8, x20
.Lzero_load_info:
    stp xzr, xzr, [x21], #16
    subs x8, x8, #16
    b.ne .Lzero_load_info

    ldr x9, =ksu_load_info_hdr_offset
    str x19, [sp, x9]
    ldr x8, =ksu_module_size
    ldr x9, =ksu_load_info_len_offset
    str x8, [sp, x9]
    mov x0, sp
    /* NUL-terminated module params, see ksu_strndup_user_adapter */
    ldr x8, =ksu_args_capsule_offset
    add x1, x23, x8
    mov x2, xzr
    bl ksu_ext_load_module
    mov w25, w0
    add sp, sp, x20
    mov w24, #KSU_STAGE_LOAD_MODULE_DONE
    cbz w25, .Lbootstrap_store_diag
    mov w24, #KSU_STAGE_LOAD_MODULE_FAILED
    b .Lbootstrap_fail
.Lbootstrap_store_diag:
    str w24, [x23, #116]
    str w25, [x23, #120]
    b .Lbootstrap_out

.Lbootstrap_fail:
    /* Diagnostic record: (stage, status) in the capsule header. */
    str w24, [x23, #116]
    str w25, [x23, #120]
    ldr x9, =ksu_has_printk
    cbz x9, .Lbootstrap_out
    adrp x0, .Lksu_err_msg
    add x0, x0, :lo12:.Lksu_err_msg
    mov w1, w24
    mov w2, w25
    ldr x9, =ksu_ext_printk
    blr x9

.Lbootstrap_out:
    ldp x25, x26, [sp], #16
    ldp x23, x24, [sp], #16
    ldp x21, x22, [sp], #16
    ldp x19, x20, [sp], #16
    ldp x29, x30, [sp], #16
    ret
    .size ksu_bootstrap, . - ksu_bootstrap

/*
 * w0: running CRC32C state (pre-final-xor)
 * x1: data pointer, x2: byte count
 * Preserves x19-x26; clobbers w0, w3-w5, x1, x2.
 */
.Lksu_crc32c_update:
    cbz x2, .Lcrc32c_done
    ldr w4, =0x82f63b78
.Lcrc32c_byte_loop:
    ldrb w3, [x1], #1
    eor w0, w0, w3
    mov w5, #8
.Lcrc32c_bit_loop:
    tst w0, #1
    lsr w0, w0, #1
    b.eq .Lcrc32c_no_xor
    eor w0, w0, w4
.Lcrc32c_no_xor:
    subs w5, w5, #1
    b.ne .Lcrc32c_bit_loop
    subs x2, x2, #1
    b.ne .Lcrc32c_byte_loop
.Lcrc32c_done:
    ret

/*
 * This replaces the arm64_memblock_init() call that reserves
 * [kernel_start, _end). x0 remains the physical kernel start; extending x1
 * makes the same reservation cover the appended capsule, then the original
 * memblock_reserve() returns directly to arm64_memblock_init().
 */
    .balign 16
    .global ksu_memblock_reserve_wrapper
    .type ksu_memblock_reserve_wrapper, %function
ksu_memblock_reserve_wrapper:
    .inst 0xd503245f              /* BTI c */
    ldr x8, =ksu_reserve_extension
    add x1, x1, x8
    b ksu_ext_memblock_reserve
    .size ksu_memblock_reserve_wrapper, . - ksu_memblock_reserve_wrapper

/*
 * load_module() calls strndup_user(uargs, ...). The pre-exec PID 1 has no
 * usable userspace mapping, so the injector redirects that one call here.
 * Only the exact capsule params address is duplicated from kernel memory;
 * normal future module loads (always user pointers) tail-call the original
 * target unchanged.
 */
    .balign 16
    .global ksu_strndup_user_adapter
    .type ksu_strndup_user_adapter, %function
ksu_strndup_user_adapter:
    .inst 0xd503245f              /* BTI c */
    ksu_capsule_virt x9, x10
    ldr x10, =ksu_args_capsule_offset
    add x9, x9, x10
    cmp x0, x9
    b.eq .Lduplicate_kernel_args
    b ksu_ext_strndup_user
.Lduplicate_kernel_args:
    stp x29, x30, [sp, #-16]!
    mov x29, sp
    ldr w1, =ksu_gfp_kernel
    bl ksu_ext_kstrdup
    cbnz x0, .Lduplicate_kernel_args_done
    mov x0, #-12                   /* ERR_PTR(-ENOMEM) */
.Lduplicate_kernel_args_done:
    ldp x29, x30, [sp], #16
    ret
    .size ksu_strndup_user_adapter, . - ksu_strndup_user_adapter

    .ltorg

    .section .rodata.ksu_bootstrap, "a"
    .balign 8
.Lksu_err_msg:
    .asciz "\nksu: bootstrap stage=%u status=%d\n"
