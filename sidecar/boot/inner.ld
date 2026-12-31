/* SPDX-License-Identifier: GPL-2.0-only */
ENTRY(sidecar_inner_entry)

SECTIONS {
    . = 0;
    .inner_header : {
        KEEP(*(.inner_header))
    }
    . = 0x40;
    .text : {
        *(.text.entry)
        *(.text*)
        *(.rodata*)
    }
    . = 0x20000;
    .data : {
        *(.data*)
    }
    . = ALIGN(8);
    __bss_start = .;
    .bss : {
        *(.bss*)
        *(COMMON)
    }
    . = ALIGN(8);
    __bss_end = .;
    /DISCARD/ : {
        *(.comment)
        *(.eh_frame*)
        *(.note*)
    }
}
