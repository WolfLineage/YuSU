/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef YUSU_SIDECAR_MOCK_PHYSMEM_H
#define YUSU_SIDECAR_MOCK_PHYSMEM_H

#include <stdint.h>

#define MOCK_LOW_BASE 0x80000000ull
#define MOCK_HIGH_BASE 0x90000000ull
#define MOCK_WINDOW_SIZE (4u * 1024u * 1024u)

void mock_phys_reset(void);

#endif /* YUSU_SIDECAR_MOCK_PHYSMEM_H */
