/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"

void inner_main(uint64_t runtime_pa) {
    sidecar_resident_main(runtime_pa);
}
