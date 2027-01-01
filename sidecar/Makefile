# SPDX-License-Identifier: GPL-2.0-only
SHELL := /bin/sh

HOST_CC ?= clang
HOST_CFLAGS ?= -std=c11 -O2 -Wall -Wextra -Werror -DSIDECAR_HOST_TEST -Iabi -Iboot -Iresident -Itests

NDK ?= /Users/kuse/xmark-sdk/ndk/30.0.16248370
HOST_TAG ?= $(shell ls "$(NDK)/toolchains/llvm/prebuilt" 2>/dev/null | head -n 1)
NDK_BIN := $(NDK)/toolchains/llvm/prebuilt/$(HOST_TAG)/bin
FW_CC ?= $(NDK_BIN)/aarch64-linux-android26-clang
FW_LD ?= $(NDK_BIN)/ld.lld
FW_OBJCOPY ?= $(NDK_BIN)/llvm-objcopy
FW_CFLAGS ?= -ffreestanding -nostdlib -fno-pic -fno-pie -fno-builtin -fno-stack-protector \
	-fno-asynchronous-unwind-tables -mgeneral-regs-only -march=armv8-a -O2 -Wall -Wextra -Werror \
	-mstrict-align \
	-Iabi -Iboot -Iresident

BUILD := build
HOST_TESTS := $(BUILD)/test_abi_layout $(BUILD)/test_fdt $(BUILD)/test_arm64_pt \
	$(BUILD)/test_kaslr_anchors $(BUILD)/test_sa_auth_elevate $(BUILD)/test_arm64_image

$(BUILD):
	mkdir -p $(BUILD)

$(BUILD)/test_abi_layout: tests/test_abi_layout.c abi/sidecar_abi.h abi/sidecar_profile.h boot/boot_common.h | $(BUILD)
	$(HOST_CC) $(HOST_CFLAGS) -o $@ tests/test_abi_layout.c

$(BUILD)/test_fdt: tests/test_fdt.c boot/fdt.h boot/boot_common.h abi/sidecar_abi.h | $(BUILD)
	$(HOST_CC) $(HOST_CFLAGS) -o $@ tests/test_fdt.c

$(BUILD)/test_arm64_pt: tests/test_arm64_pt.c resident/arm64_pt.c tests/mock_physmem.c resident/resident.h | $(BUILD)
	$(HOST_CC) $(HOST_CFLAGS) -o $@ tests/test_arm64_pt.c resident/arm64_pt.c tests/mock_physmem.c

$(BUILD)/test_kaslr_anchors: tests/test_kaslr_anchors.c resident/kaslr_anchors.c tests/mock_physmem.c resident/resident.h | $(BUILD)
	$(HOST_CC) $(HOST_CFLAGS) -o $@ tests/test_kaslr_anchors.c resident/kaslr_anchors.c tests/mock_physmem.c

$(BUILD)/test_sa_auth_elevate: tests/test_sa_auth_elevate.c resident/sa_mailbox.c resident/cred_elevate.c \
		resident/arm64_pt.c resident/hmac_sha256.c tests/mock_physmem.c resident/resident.h | $(BUILD)
	$(HOST_CC) $(HOST_CFLAGS) -o $@ tests/test_sa_auth_elevate.c resident/sa_mailbox.c \
		resident/cred_elevate.c resident/arm64_pt.c resident/hmac_sha256.c tests/mock_physmem.c

$(BUILD)/test_arm64_image: tests/test_arm64_image.c boot/boot_common.h abi/sidecar_abi.h \
		$(BUILD)/sidecar_inner.bin | $(BUILD)
	$(HOST_CC) $(HOST_CFLAGS) -DSIDECAR_INNER_BIN_PATH='"$(BUILD)/sidecar_inner.bin"' \
		-o $@ tests/test_arm64_image.c

host-test: $(HOST_TESTS)
	@set -e; for test in $(HOST_TESTS); do echo "== $$test"; "./$$test"; done

build/%.o: boot/%.c | $(BUILD)
	$(FW_CC) $(FW_CFLAGS) -c $< -o $@

build/%.o: boot/%.S | $(BUILD)
	$(FW_CC) $(FW_CFLAGS) -c $< -o $@

build/%.o: resident/%.c | $(BUILD)
	$(FW_CC) $(FW_CFLAGS) -c $< -o $@

build/%.o: resident/%.S | $(BUILD)
	$(FW_CC) $(FW_CFLAGS) -c $< -o $@

OUTER_OBJS := $(BUILD)/outer_header.o $(BUILD)/outer_main.o $(BUILD)/freestanding.o
INNER_OBJS := $(BUILD)/inner_header.o $(BUILD)/inner_main.o $(BUILD)/entry.o $(BUILD)/vectors.o \
	$(BUILD)/mmu.o $(BUILD)/gic_timer.o $(BUILD)/physmem.o $(BUILD)/resident_main.o \
	$(BUILD)/arm64_pt.o $(BUILD)/kaslr_anchors.o $(BUILD)/hmac_sha256.o $(BUILD)/cred_elevate.o \
	$(BUILD)/sa_mailbox.o $(BUILD)/freestanding.o

$(BUILD)/sidecar_outer.elf: $(OUTER_OBJS) boot/outer.ld
	$(FW_LD) -T boot/outer.ld -o $@ $(OUTER_OBJS)

$(BUILD)/sidecar_outer.bin: $(BUILD)/sidecar_outer.elf
	$(FW_OBJCOPY) -O binary $< $@

$(BUILD)/sidecar_inner.elf: $(INNER_OBJS) boot/inner.ld
	$(FW_LD) -T boot/inner.ld -o $@ $(INNER_OBJS)

$(BUILD)/sidecar_inner.bin: $(BUILD)/sidecar_inner.elf
	$(FW_OBJCOPY) -O binary $< $@

firmware: $(BUILD)/sidecar_outer.bin $(BUILD)/sidecar_inner.bin
	python3 scripts/verify_image.py $(BUILD)/sidecar_outer.bin $(BUILD)/sidecar_inner.bin

clean:
	rm -rf $(BUILD)

.PHONY: host-test firmware clean
