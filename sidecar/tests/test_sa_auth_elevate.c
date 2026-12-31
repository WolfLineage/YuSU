/* SPDX-License-Identifier: GPL-2.0-only */
#include <stdio.h>
#include <string.h>

#include "boot_common.h"
#include "mock_physmem.h"
#include "resident.h"

#define CHECK(condition)                                                                           \
    do {                                                                                           \
        if (!(condition)) {                                                                        \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition);                   \
            return 1;                                                                              \
        }                                                                                          \
    } while (0)

#define FULL_CAPS ((1ull << 41) - 1ull)

static const uint8_t AUTH_KEY[32] = {
    0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x1b, 0x1c, 0x1d, 0x1e, 0x1f,
    0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x29, 0x2a, 0x2b, 0x2c, 0x2d, 0x2e, 0x2f,
};

static uint64_t linear_kva(uint64_t pa) {
    return 0xffff000000000000ull + (pa - 0x80000000ull);
}

static void put_le32(uint8_t *out, uint32_t value) {
    out[0] = (uint8_t)value;
    out[1] = (uint8_t)(value >> 8);
    out[2] = (uint8_t)(value >> 16);
    out[3] = (uint8_t)(value >> 24);
}

static void put_le64(uint8_t *out, uint64_t value) {
    for (int i = 0; i < 8; i++)
        out[i] = (uint8_t)(value >> (i * 8));
}

static void sign_request(struct sidecar_sa_request *req, const uint8_t key[32]) {
    uint8_t input[SIDECAR_HMAC_INPUT_SIZE];
    put_le64(input, req->nonce);
    put_le32(input + 8, req->opcode);
    put_le32(input + 12, (uint32_t)req->pid);
    put_le32(input + 16, req->uid);
    put_le32(input + 20, req->flags);
    sidecar_hmac_sha256(key, 32, input, sizeof(input), req->hmac);
}

static void reset_mailbox(struct sidecar_sa_mailbox *mailbox) {
    memset(mailbox, 0, sizeof(*mailbox));
    mailbox->magic = SIDECAR_SA_MAILBOX_MAGIC;
    mailbox->version = SIDECAR_SA_MAILBOX_VERSION;
    mailbox->state = SIDECAR_SA_STATE_REQUEST;
    mailbox->req.magic = SIDECAR_SA_MAILBOX_MAGIC;
    mailbox->req.version = SIDECAR_SA_MAILBOX_VERSION;
    mailbox->req.state = SIDECAR_SA_STATE_REQUEST;
}

static int test_hash_vectors(void) {
    uint8_t digest[32];
    sidecar_sha256((const uint8_t *)"abc", 3, digest);
    static const uint8_t sha_abc[32] = {
        0xba, 0x78, 0x16, 0xbf, 0x8f, 0x01, 0xcf, 0xea, 0x41, 0x41, 0x40, 0xde, 0x5d, 0xae, 0x22,
        0x23, 0xb0, 0x03, 0x61, 0xa3, 0x96, 0x17, 0x7a, 0x9c, 0xb4, 0x10, 0xff, 0x61, 0xf2, 0x00,
        0x15, 0xad,
    };
    CHECK(memcmp(digest, sha_abc, 32) == 0);
    uint8_t key[20];
    for (int i = 0; i < 20; i++)
        key[i] = 0x0b;
    uint8_t mac[32];
    sidecar_hmac_sha256(key, 20, (const uint8_t *)"Hi There", 8, mac);
    static const uint8_t hmac_rfc[32] = {
        0xb0, 0x34, 0x4c, 0x61, 0xd8, 0xdb, 0x38, 0x53, 0x5c, 0xa8, 0xaf, 0xce, 0xaf, 0x0b, 0xf1,
        0x2b, 0x88, 0x1d, 0xc2, 0x00, 0xc9, 0x83, 0x3d, 0xa7, 0x26, 0xe9, 0x37, 0x6c, 0x2e, 0x32,
        0xcf, 0xf7,
    };
    CHECK(memcmp(mac, hmac_rfc, 32) == 0);
    CHECK(sidecar_hmac_equal(mac, hmac_rfc));
    mac[0] ^= 1;
    CHECK(!sidecar_hmac_equal(mac, hmac_rfc));

    /* Shared canonical sidecar HMAC vector (aligned with userspace/ksu-core/src/sidecar.rs). */
    const uint8_t vector_input[SIDECAR_HMAC_INPUT_SIZE] = {
        0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00,
        0xd2, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    };
    static const uint8_t vector_mac[32] = {
        0xb4, 0x5e, 0x48, 0x35, 0xe0, 0x50, 0xf1, 0xb8, 0x11, 0xdf, 0x86, 0xce, 0xef, 0x0e, 0x69, 0x66,
        0x37, 0xc1, 0x70, 0xcd, 0xe3, 0xdb, 0x6c, 0xcd, 0x42, 0xbc, 0x94, 0x9c, 0xe6, 0x42, 0xa4, 0x21,
    };
    sidecar_hmac_sha256(AUTH_KEY, 32, vector_input, sizeof(vector_input), mac);
    CHECK(memcmp(mac, vector_mac, 32) == 0);
    struct sidecar_sa_request signed_req;
    memset(&signed_req, 0, sizeof(signed_req));
    signed_req.nonce = 1;
    signed_req.opcode = SIDECAR_OP_PING;
    signed_req.pid = 1234;
    signed_req.uid = 0;
    signed_req.flags = 0;
    sign_request(&signed_req, AUTH_KEY);
    CHECK(memcmp(signed_req.hmac, vector_mac, 32) == 0);
    return 0;
}

static uint64_t linear_kva_custom(uint64_t pa, uint64_t page_offset, uint64_t memstart_bits) {
    return page_offset + (pa - memstart_bits);
}

static int test_39bit_init_cred_translation(const struct sidecar_kernel_profile *profile,
                                            const struct sidecar_kaslr_anchors *base_anchors) {
    mock_phys_reset();
    const uint64_t page_offset = 0xffffffc000000000ull;
    const uint64_t memstart_bits = 0xffffffff80000000ull; /* -0x80000000 as signed s64 */
    const uint64_t runtime_text = 0xffffffd000000000ull;
    const uint64_t kernel_phys = 0x90000000ull;
    uint64_t init_task = 0x80000000ull;
    uint64_t target_task = 0x80001000ull;
    uint64_t cred_pa = 0x80002000ull;
    uint64_t security_pa = 0x80003000ull;
    uint64_t init_cred_pa = 0x80004000ull;
    uint64_t init_security_pa = 0x80005000ull;
    sidecar_phys_write32(init_task + 16, 0);
    sidecar_phys_write32(init_task + 20, 0);
    sidecar_phys_write64(init_task + 48,
                         linear_kva_custom(init_cred_pa, page_offset, memstart_bits));
    sidecar_phys_write64(init_task + 56,
                         linear_kva_custom(init_cred_pa, page_offset, memstart_bits));
    sidecar_phys_write64(target_task + 48, linear_kva_custom(cred_pa, page_offset, memstart_bits));
    sidecar_phys_write64(target_task + 56, linear_kva_custom(cred_pa, page_offset, memstart_bits));
    sidecar_phys_write32(target_task + 16, 4321);
    sidecar_phys_write32(target_task + 20, 4321);
    sidecar_phys_write(target_task + 24, "yusu_sidecar", 13);
    sidecar_phys_write64(target_task + 64, (1ull << SIDECAR_TIF_SECCOMP_BIT) | 1ull);
    sidecar_phys_write32(init_cred_pa + 0, 1);
    for (uint32_t i = 0; i < 5; i++)
        sidecar_phys_write64(init_cred_pa + 40 + i * 8, FULL_CAPS);
    sidecar_phys_write64(init_cred_pa + 80,
                         linear_kva_custom(init_security_pa, page_offset, memstart_bits));
    sidecar_phys_write32(init_security_pa + 8, 0x1a);
    sidecar_phys_write32(cred_pa + 0, 1);
    for (uint32_t i = 0; i < 8; i++)
        sidecar_phys_write32(cred_pa + 4 + i * 4, 3000 + i);
    for (uint32_t i = 0; i < 5; i++)
        sidecar_phys_write64(cred_pa + 40 + i * 8, 0);
    sidecar_phys_write64(cred_pa + 80, linear_kva_custom(security_pa, page_offset, memstart_bits));
    sidecar_phys_write32(security_pa + 8, 5);

    struct sidecar_kaslr_anchors anchors = *base_anchors;
    anchors.page_offset = page_offset;
    anchors.va_bits = 39ull;
    anchors.checksum = sidecar_checksum_skip(&anchors, sizeof(anchors), 88, 4);
    struct sidecar_manifest manifest;
    memset(&manifest, 0, sizeof(manifest));
    manifest.profile = *profile;
    manifest.anchors = anchors;
    manifest.authorized_uid = 2000;
    struct sidecar_boot_trace trace;
    sidecar_trace_init(&trace);
    struct sidecar_sa_context ctx;
    sidecar_sa_init_context(&ctx, &manifest, runtime_text, memstart_bits, page_offset,
                            kernel_phys, init_task, &trace);
    ctx.profile_ready = 1;
    uint64_t translated = 0;
    uint64_t init_cred_va = linear_kva_custom(init_cred_pa, page_offset, memstart_bits);
    uint64_t cred_va = linear_kva_custom(cred_pa, page_offset, memstart_bits);
    CHECK(sidecar_kva_to_phys_any(&ctx, init_cred_va, &translated) == SIDECAR_OK);
    CHECK(translated == init_cred_pa);
    CHECK(sidecar_kva_to_phys(&ctx, cred_va, &translated) == SIDECAR_OK);
    CHECK(translated == cred_pa);
    CHECK(sidecar_cred_elevate(&ctx, target_task) == SIDECAR_OK);
    for (uint32_t i = 0; i < 8; i++)
        CHECK(sidecar_phys_read32(cred_pa + 4 + i * 4) == 0);
    for (uint32_t i = 0; i < 5; i++)
        CHECK(sidecar_phys_read64(cred_pa + 40 + i * 8) == FULL_CAPS);
    CHECK(sidecar_phys_read32(security_pa + 8) == 0x1a);
    CHECK((sidecar_phys_read64(target_task + 64) & (1ull << SIDECAR_TIF_SECCOMP_BIT)) == 0);
    return 0;
}

int main(void) {
    if (test_hash_vectors() != 0)
        return 1;
    mock_phys_reset();

    struct sidecar_kernel_profile profile;
    memset(&profile, 0, sizeof(profile));
    profile.magic = SIDECAR_PROFILE_MAGIC;
    profile.version = SIDECAR_PROFILE_VERSION;
    profile.size = SIDECAR_PROFILE_SIZE;
    profile.task_size = 96;
    profile.task_tasks = 0;
    profile.task_pid = 16;
    profile.task_tgid = 20;
    profile.task_comm = 24;
    profile.task_comm_size = 16;
    profile.task_mm = 40;
    profile.task_cred = 48;
    profile.task_real_cred = 56;
    profile.task_thread_info = 64;
    profile.task_thread_info_flags = 64;
    profile.mm_size = 64;
    profile.mm_pgd = 8;
    profile.cred_size = 128;
    profile.cred_usage = 0;
    profile.cred_uid = 4;
    profile.cred_gid = 8;
    profile.cred_suid = 12;
    profile.cred_sgid = 16;
    profile.cred_euid = 20;
    profile.cred_egid = 24;
    profile.cred_fsuid = 28;
    profile.cred_fsgid = 32;
    profile.cred_cap_inheritable = 40;
    profile.cred_cap_permitted = 48;
    profile.cred_cap_effective = 56;
    profile.cred_cap_bset = 64;
    profile.cred_cap_ambient = 72;
    profile.cred_security = 80;
    profile.selinux_sid = 8;
    profile.selinux_kind = SIDECAR_SELINUX_TASK;
    profile.uid_size = 4;
    profile.cap_size = 8;
    profile.sid_size = 4;
    profile.checksum = sidecar_checksum_skip(&profile, sizeof(profile), 96, 4);

    struct sidecar_kaslr_anchors anchors;
    memset(&anchors, 0, sizeof(anchors));
    anchors.magic = SIDECAR_ANCHORS_MAGIC;
    anchors.version = SIDECAR_ANCHORS_VERSION;
    anchors.size = SIDECAR_ANCHORS_SIZE;
    anchors.text_addr = 0xffffffc008000000ull;
    anchors.init_task_addr = anchors.text_addr + 0x100000ull;
    anchors.kimage_voffset_addr = anchors.text_addr + 0x2000ull;
    anchors.memstart_addr_addr = anchors.text_addr + 0x2008ull;
    anchors.image_size = 0x200000ull;
    anchors.page_offset = 0xffff000000000000ull;
    anchors.va_bits = 48ull;
    anchors.checksum = sidecar_checksum_skip(&anchors, sizeof(anchors), 88, 4);

    struct sidecar_manifest manifest;
    memset(&manifest, 0, sizeof(manifest));
    manifest.magic = SIDECAR_MANIFEST_MAGIC;
    manifest.version = SIDECAR_MANIFEST_VERSION;
    manifest.size = SIDECAR_MANIFEST_SIZE;
    manifest.profile = profile;
    manifest.anchors = anchors;
    memcpy(manifest.auth_key, AUTH_KEY, sizeof(AUTH_KEY));
    manifest.authorized_uid = 2000;

    uint64_t init_task = 0x80000000ull;
    uint64_t target_task = 0x80001000ull;
    uint64_t cred_pa = 0x80002000ull;
    uint64_t security_pa = 0x80003000ull;
    uint64_t init_cred_pa = 0x80004000ull;
    uint64_t init_security_pa = 0x80005000ull;

    sidecar_phys_write32(init_task + 16, 0);
    sidecar_phys_write32(init_task + 20, 0);
    sidecar_phys_write64(init_task + 0, linear_kva(target_task));
    sidecar_phys_write64(init_task + 8, linear_kva(target_task));
    sidecar_phys_write64(init_task + 48, linear_kva(init_cred_pa));

    sidecar_phys_write64(target_task + 0, linear_kva(init_task));
    sidecar_phys_write32(target_task + 16, 1234);
    sidecar_phys_write32(target_task + 20, 1234);
    sidecar_phys_write(target_task + 24, "yusu_sidecar", 13);
    sidecar_phys_write64(target_task + 48, linear_kva(cred_pa));
    sidecar_phys_write64(target_task + 56, linear_kva(cred_pa));
    sidecar_phys_write64(target_task + 64, (1ull << SIDECAR_TIF_SECCOMP_BIT) | 1ull);

    sidecar_phys_write32(init_cred_pa + 0, 1);
    for (uint32_t i = 0; i < 5; i++)
        sidecar_phys_write64(init_cred_pa + 40 + i * 8, FULL_CAPS);
    sidecar_phys_write64(init_cred_pa + 80, linear_kva(init_security_pa));
    sidecar_phys_write32(init_security_pa + 8, 0x1a);

    sidecar_phys_write32(cred_pa + 0, 1);
    for (uint32_t i = 0; i < 8; i++)
        sidecar_phys_write32(cred_pa + 4 + i * 4, 1000 + i);
    for (uint32_t i = 0; i < 5; i++)
        sidecar_phys_write64(cred_pa + 40 + i * 8, 0);
    sidecar_phys_write64(cred_pa + 80, linear_kva(security_pa));
    sidecar_phys_write32(security_pa + 8, 5);

    struct sidecar_boot_trace trace;
    sidecar_trace_init(&trace);
    struct sidecar_sa_context ctx;
    sidecar_sa_init_context(&ctx, &manifest, 0xffffffc090000000ull, 0x80000000ull,
                            0xffff000000000000ull, 0x90000000ull, init_task, &trace);
    ctx.profile_ready = 1;

    struct sidecar_sa_mailbox mailbox;
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_GET_CHALLENGE;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 2001;
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 2001, target_task) == SIDECAR_ERR_UID);
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_GET_CHALLENGE;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    uint64_t nonce = mailbox.resp.nonce;
    CHECK(nonce != 0 && mailbox.state == SIDECAR_SA_STATE_RESPONSE);

    uint8_t wrong_key[32];
    memcpy(wrong_key, AUTH_KEY, 32);
    wrong_key[0] ^= 0xff;
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_PING;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    mailbox.req.nonce = nonce;
    sign_request(&mailbox.req, wrong_key);
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_ERR_AUTH);

    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_PING;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 2001;
    mailbox.req.nonce = nonce;
    sign_request(&mailbox.req, AUTH_KEY);
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 2001, target_task) ==
          SIDECAR_ERR_UID);

    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_PING;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    mailbox.req.nonce = nonce;
    sign_request(&mailbox.req, AUTH_KEY);
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    CHECK(mailbox.resp.result == 0x59555355ull);
    /* Replay of the consumed nonce must be rejected. */
    mailbox.state = SIDECAR_SA_STATE_REQUEST;
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) ==
          SIDECAR_ERR_NONCE);

    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_GET_CHALLENGE;
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    nonce = mailbox.resp.nonce;
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_ELEVATE_TASK;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    mailbox.req.nonce = nonce;
    mailbox.req.arg0 = 5678;
    sign_request(&mailbox.req, AUTH_KEY);
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_ERR_UID);
    /* The failed wrong-pid request consumed the nonce, request a new one. */
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_GET_CHALLENGE;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    nonce = mailbox.resp.nonce;
    sidecar_phys_write32(cred_pa + 0, 2);
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_ELEVATE_TASK;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    mailbox.req.nonce = nonce;
    mailbox.req.arg0 = 1234;
    sign_request(&mailbox.req, AUTH_KEY);
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) ==
          SIDECAR_ERR_USAGE);

    sidecar_phys_write32(cred_pa + 0, 1);
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_GET_CHALLENGE;
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    nonce = mailbox.resp.nonce;
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_ELEVATE_TASK;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    mailbox.req.nonce = nonce;
    mailbox.req.arg0 = 1234;
    sign_request(&mailbox.req, AUTH_KEY);
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    for (uint32_t i = 0; i < 8; i++)
        CHECK(sidecar_phys_read32(cred_pa + 4 + i * 4) == 0);
    for (uint32_t i = 0; i < 5; i++)
        CHECK(sidecar_phys_read64(cred_pa + 40 + i * 8) == FULL_CAPS);
    CHECK(sidecar_phys_read32(security_pa + 8) == 0x1a);
    CHECK((sidecar_phys_read64(target_task + 64) & (1ull << SIDECAR_TIF_SECCOMP_BIT)) == 0);
    CHECK((sidecar_phys_read64(target_task + 64) & 1ull) == 1ull);
    CHECK(trace.failed_stage == 0);
    CHECK(trace.head >= 1);

    /* Profile flag SKIP_SECCOMP preserves TIF_SECCOMP. */
    sidecar_phys_write64(target_task + 64, (1ull << SIDECAR_TIF_SECCOMP_BIT) | 1ull);
    ctx.profile.flags |= SIDECAR_PROFILE_FLAG_SKIP_SECCOMP;
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_GET_CHALLENGE;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    nonce = mailbox.resp.nonce;
    reset_mailbox(&mailbox);
    mailbox.req.opcode = SIDECAR_OP_ELEVATE_TASK;
    mailbox.req.pid = 1234;
    mailbox.req.uid = 0;
    mailbox.req.nonce = nonce;
    mailbox.req.arg0 = 1234;
    sign_request(&mailbox.req, AUTH_KEY);
    CHECK(sidecar_sa_handle_mailbox(&ctx, &mailbox, 1234, 0, target_task) == SIDECAR_OK);
    CHECK((sidecar_phys_read64(target_task + 64) & (1ull << SIDECAR_TIF_SECCOMP_BIT)) != 0);
    ctx.profile.flags &= ~SIDECAR_PROFILE_FLAG_SKIP_SECCOMP;

    CHECK(test_39bit_init_cred_translation(&profile, &anchors) == 0);

    printf("test_sa_auth_elevate: ok\n");
    return 0;
}
