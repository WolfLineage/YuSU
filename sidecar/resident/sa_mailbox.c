/* SPDX-License-Identifier: GPL-2.0-only */
#include "resident.h"
#include "boot_common.h"

#define SA_CLIENT_COMM_PREFIX "yusu_sidecar"
#define SA_CLIENT_COMM_LEN 12u
#define SA_TASK_SCAN_LIMIT 16384u

static void write_le32(uint8_t *out, uint32_t value) {
    out[0] = (uint8_t)value;
    out[1] = (uint8_t)(value >> 8);
    out[2] = (uint8_t)(value >> 16);
    out[3] = (uint8_t)(value >> 24);
}

static void write_le64(uint8_t *out, uint64_t value) {
    for (int i = 0; i < 8; i++)
        out[i] = (uint8_t)(value >> (i * 8));
}

static inline void sa_dmb_ishst(void) {
#if defined(__aarch64__) && !defined(SIDECAR_HOST_TEST)
    __asm__ volatile("dmb ishst" ::: "memory");
#else
    __atomic_thread_fence(__ATOMIC_RELEASE);
#endif
}

static void sa_hmac_input(uint8_t out[SIDECAR_HMAC_INPUT_SIZE], uint64_t nonce, uint32_t opcode,
                          int32_t pid, uint32_t uid, uint32_t flags) {
    write_le64(out, nonce);
    write_le32(out + 8, opcode);
    write_le32(out + 12, (uint32_t)pid);
    write_le32(out + 16, uid);
    write_le32(out + 20, flags);
}

static int sa_respond(struct sidecar_sa_mailbox *mailbox, int32_t status, uint64_t result,
                      uint32_t data_len) {
    mailbox->resp.status = status;
    mailbox->resp.result = result;
    mailbox->resp.data_len = data_len;
    mailbox->resp.flags = 0;
    mailbox->resp.reserved = 0;
    sa_dmb_ishst();
    __atomic_store_n(&mailbox->state, SIDECAR_SA_STATE_RESPONSE, __ATOMIC_RELEASE);
    return status;
}

void sidecar_sa_init_context(struct sidecar_sa_context *ctx,
                             const struct sidecar_manifest *manifest, uint64_t runtime_text_va,
                             uint64_t runtime_memstart_addr, uint64_t page_offset,
                             uint64_t kernel_phys_base, uint64_t init_task_phys,
                             struct sidecar_boot_trace *trace) {
    sidecar_memset(ctx, 0, sizeof(*ctx));
    ctx->profile = manifest->profile;
    ctx->anchors = manifest->anchors;
    sidecar_memcpy(ctx->auth_key, manifest->auth_key, sizeof(ctx->auth_key));
    ctx->authorized_uid = manifest->authorized_uid;
    ctx->trace = trace;
    ctx->runtime_text_va = runtime_text_va;
    ctx->runtime_memstart_addr = runtime_memstart_addr;
    ctx->page_offset = page_offset;
    ctx->kernel_phys_base = kernel_phys_base;
    ctx->init_task_phys = init_task_phys;
    ctx->issued_nonce = 0;
    ctx->last_used_nonce = 0;
}

static int task_next_phys(const struct sidecar_sa_context *ctx, uint64_t task_phys,
                          uint64_t *next_phys) {
    uint64_t next_va = sidecar_phys_read64(task_phys + ctx->profile.task_tasks);
    if (next_va == 0)
        return -1;
    uint64_t next_pa = 0;
    if (sidecar_kva_to_phys_any(ctx, next_va, &next_pa) != SIDECAR_OK)
        return -1;
    if (next_pa < ctx->profile.task_tasks)
        return -1;
    *next_phys = next_pa - ctx->profile.task_tasks;
    return 0;
}

int sidecar_sa_find_task_by_pid(const struct sidecar_sa_context *ctx, uint32_t pid,
                                uint64_t *task_phys_out) {
    if (!ctx || !task_phys_out || !ctx->profile_ready)
        return SIDECAR_ERR_NO_PROFILE;
    uint64_t task = ctx->init_task_phys;
    for (uint32_t i = 0; i < SA_TASK_SCAN_LIMIT; i++) {
        uint32_t task_pid = sidecar_phys_read32(task + ctx->profile.task_pid);
        if (task_pid == pid) {
            *task_phys_out = task;
            return SIDECAR_OK;
        }
        uint64_t next = 0;
        if (task_next_phys(ctx, task, &next) != 0)
            break;
        if (next == ctx->init_task_phys)
            break;
        task = next;
    }
    return SIDECAR_ERR_NOT_FOUND;
}

int sidecar_sa_handle_mailbox(struct sidecar_sa_context *ctx,
                              struct sidecar_sa_mailbox *mailbox, uint32_t peer_pid,
                              uint32_t peer_uid, uint64_t peer_task_phys) {
    if (!ctx || !mailbox)
        return SIDECAR_ERR_INVALID;
    if (mailbox->magic != SIDECAR_SA_MAILBOX_MAGIC ||
        mailbox->version != SIDECAR_SA_MAILBOX_VERSION)
        return SIDECAR_ERR_INVALID;
    if (mailbox->state != SIDECAR_SA_STATE_REQUEST)
        return SIDECAR_ERR_INVALID;
    struct sidecar_sa_request *req = &mailbox->req;
    if (req->magic != SIDECAR_SA_MAILBOX_MAGIC || req->version != SIDECAR_SA_MAILBOX_VERSION)
        return sa_respond(mailbox, SIDECAR_ERR_INVALID, 0, 0);

    if (req->opcode == SIDECAR_OP_GET_CHALLENGE) {
        if (peer_uid != 0 && peer_uid != ctx->authorized_uid)
            return sa_respond(mailbox, SIDECAR_ERR_UID, 0, 0);
        if (ctx->issued_nonce == ~0ull)
            return sa_respond(mailbox, SIDECAR_ERR_INVALID, 0, 0);
        ctx->issued_nonce++;
        mailbox->resp.nonce = ctx->issued_nonce;
        return sa_respond(mailbox, SIDECAR_OK, ctx->issued_nonce, 0);
    }

    if (req->nonce == 0 || req->nonce != ctx->issued_nonce ||
        req->nonce <= ctx->last_used_nonce)
        return sa_respond(mailbox, SIDECAR_ERR_NONCE, 0, 0);

    uint8_t input[SIDECAR_HMAC_INPUT_SIZE];
    uint8_t expected[32];
    sa_hmac_input(input, req->nonce, req->opcode, req->pid, req->uid, req->flags);
    sidecar_hmac_sha256(ctx->auth_key, sizeof(ctx->auth_key), input, sizeof(input), expected);
    if (!sidecar_hmac_equal(expected, req->hmac))
        return sa_respond(mailbox, SIDECAR_ERR_AUTH, 0, 0);

    if (req->pid != (int32_t)peer_pid || req->uid != peer_uid)
        return sa_respond(mailbox, SIDECAR_ERR_UID, 0, 0);
    if (peer_uid != 0 && peer_uid != ctx->authorized_uid)
        return sa_respond(mailbox, SIDECAR_ERR_UID, 0, 0);
    ctx->last_used_nonce = req->nonce;

    switch (req->opcode) {
    case SIDECAR_OP_PING:
        return sa_respond(mailbox, SIDECAR_OK, 0x59555355ull, 0);
    case SIDECAR_OP_GET_INFO: {
        uint64_t info = ((uint64_t)ctx->profile_ready << 32) | SIDECAR_ABI_VERSION;
        return sa_respond(mailbox, SIDECAR_OK, info, 0);
    }
    case SIDECAR_OP_GET_TRACE: {
        if (!ctx->trace)
            return sa_respond(mailbox, SIDECAR_ERR_NOSYS, 0, 0);
        uint64_t offset = req->arg0;
        uint64_t length = req->arg1;
        if (offset >= SIDECAR_BOOT_TRACE_SIZE)
            return sa_respond(mailbox, SIDECAR_ERR_INVALID, 0, 0);
        uint64_t available = SIDECAR_BOOT_TRACE_SIZE - offset;
        if (length > available)
            length = available;
        if (length > SIDECAR_SA_DATA_MAX)
            length = SIDECAR_SA_DATA_MAX;
        sidecar_memcpy(mailbox->data, (const uint8_t *)ctx->trace + offset, (size_t)length);
        return sa_respond(mailbox, SIDECAR_OK, 0, (uint32_t)length);
    }
    case SIDECAR_OP_ELEVATE_TASK: {
        uint32_t target_pid = (uint32_t)req->arg0;
        if (target_pid != peer_pid)
            return sa_respond(mailbox, SIDECAR_ERR_UID, 0, 0);
        uint64_t target_task = 0;
        int rc = sidecar_sa_find_task_by_pid(ctx, target_pid, &target_task);
        if (rc != SIDECAR_OK)
            return sa_respond(mailbox, rc, 0, 0);
        if (peer_task_phys != 0 && target_task != peer_task_phys)
            return sa_respond(mailbox, SIDECAR_ERR_UID, 0, 0);
        rc = sidecar_cred_elevate(ctx, target_task);
        if (rc == SIDECAR_OK && ctx->trace)
            sidecar_trace_log(ctx->trace, SIDECAR_STAGE_INNER_ELEVATED, SIDECAR_OK, target_pid,
                              target_task);
        return sa_respond(mailbox, rc, target_pid, 0);
    }
    default:
        return sa_respond(mailbox, SIDECAR_ERR_NOSYS, 0, 0);
    }
}

int sidecar_sa_poll(struct sidecar_sa_context *ctx) {
    if (!ctx || !ctx->profile_ready)
        return 0;
    if (ctx->anchors.va_bits != 39ull && ctx->anchors.va_bits != 48ull)
        return 0;
    uint32_t va_bits = (uint32_t)ctx->anchors.va_bits;
    struct sidecar_sa_mailbox mailbox;
    uint64_t task = ctx->init_task_phys;
    for (uint32_t iteration = 0; iteration < SA_TASK_SCAN_LIMIT; iteration++) {
        uint64_t mm_va = sidecar_phys_read64(task + ctx->profile.task_mm);
        if (mm_va != 0) {
            char comm[16];
            sidecar_phys_read(task + ctx->profile.task_comm, comm, sizeof(comm));
            if (sidecar_memcmp(comm, SA_CLIENT_COMM_PREFIX, SA_CLIENT_COMM_LEN) == 0) {
                uint64_t cred_va = sidecar_phys_read64(task + ctx->profile.task_cred);
                uint64_t cred_pa = 0;
                uint64_t mm_pa = 0;
                if (sidecar_kva_to_phys_any(ctx, cred_va, &cred_pa) == SIDECAR_OK &&
                    sidecar_kva_to_phys_any(ctx, mm_va, &mm_pa) == SIDECAR_OK) {
                    uint32_t uid = sidecar_phys_read32(cred_pa + ctx->profile.cred_uid);
                    uint32_t pid = sidecar_phys_read32(task + ctx->profile.task_pid);
                    uint64_t pgd_va = sidecar_phys_read64(mm_pa + ctx->profile.mm_pgd);
                    uint64_t pgd_pa = 0;
                    if (sidecar_kva_to_phys_any(ctx, pgd_va, &pgd_pa) == SIDECAR_OK) {
                        uint64_t mailbox_pa = 0;
                        if (sidecar_arm64_pt_translate(pgd_pa, SIDECAR_SA_MAILBOX_VA, va_bits,
                                                       &mailbox_pa) == 0 &&
                            sidecar_phys_read(mailbox_pa, &mailbox, sizeof(mailbox)) == 0) {
                            if (mailbox.magic == SIDECAR_SA_MAILBOX_MAGIC &&
                                mailbox.version == SIDECAR_SA_MAILBOX_VERSION &&
                                mailbox.state == SIDECAR_SA_STATE_REQUEST) {
                                sidecar_sa_handle_mailbox(ctx, &mailbox, pid, uid, task);
                                if (mailbox.state == SIDECAR_SA_STATE_RESPONSE) {
                                    size_t resp_offset = offsetof(struct sidecar_sa_mailbox, resp);
                                    uint32_t payload_len =
                                        (uint32_t)(sizeof(mailbox.resp) + sizeof(mailbox.data));
                                    if (sidecar_phys_write(
                                            mailbox_pa + resp_offset,
                                            ((const uint8_t *)&mailbox) + resp_offset,
                                            payload_len) != 0)
                                        return 0;
                                    sa_dmb_ishst();
                                    sidecar_phys_write32(
                                        mailbox_pa + offsetof(struct sidecar_sa_mailbox, state),
                                        SIDECAR_SA_STATE_RESPONSE);
                                } else {
                                    sidecar_phys_write(mailbox_pa, &mailbox, sizeof(mailbox));
                                }
                                return 1;
                            }
                        }
                    }
                }
            }
        }
        uint64_t next = 0;
        if (task_next_phys(ctx, task, &next) != 0)
            break;
        if (next == ctx->init_task_phys)
            break;
        task = next;
    }
    return 0;
}
