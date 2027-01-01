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
    . = ALIGN(8);
    __bss_start = .;
    .bss : {
        *(.bss*)
        *(COMMON)
    }
    .bss.stack (NOLOAD) : ALIGN(16) {
        . += 0x4000;
        . = ALIGN(16);
        __boot_stack_top = .;
    }
    . = ALIGN(8);
    __bss_end = .;
    /DISCARD/ : {
        *(.comment)
        *(.eh_frame*)
        *(.note*)
    }
}
ASSERT(__bss_end <= 0x10000, "outer footprint exceeds 64 KiB");
