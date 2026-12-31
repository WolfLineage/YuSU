/* SPDX-License-Identifier: GPL-2.0-only */
ENTRY(outer_entry)

SECTIONS {
    . = 0;
    .outer_header : {
        KEEP(*(.outer_header))
    }
    . = 0x40;
    .outer_meta : {
        KEEP(*(.outer_meta))
    }
    . = 0x80;
    .text : {
        *(.text.outer_entry)
        *(.text*)
        *(.rodata*)
    }
    .data : {
        *(.data*)
    }
    __bss_start = .;
    .bss : {
        *(.bss*)
        *(COMMON)
    }
    __bss_end = .;
    /DISCARD/ : {
        *(.comment)
        *(.eh_frame*)
        *(.note*)
    }
}
