#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/types.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#ifndef AT_FDCWD
#define AT_FDCWD (-100)
#endif

#ifndef O_DIRECTORY
#define O_DIRECTORY 0200000
#endif

#ifndef STATX_BASIC_STATS
#define STATX_BASIC_STATS 0x000007ffU
#endif

#ifndef __NR_faccessat2
#if defined(__aarch64__) || defined(__x86_64__) || defined(__riscv)
#define __NR_faccessat2 439
#endif
#endif

#ifndef __NR_openat2
#if defined(__aarch64__) || defined(__x86_64__) || defined(__riscv)
#define __NR_openat2 437
#endif
#endif

#ifndef __NR_statx
#if defined(__aarch64__) || defined(__riscv)
#define __NR_statx 291
#elif defined(__x86_64__)
#define __NR_statx 332
#endif
#endif

#ifndef __NR_fstat
#if defined(__aarch64__) || defined(__riscv)
#define __NR_fstat 80
#elif defined(__x86_64__)
#define __NR_fstat 5
#endif
#endif

struct bench_open_how {
    uint64_t flags;
    uint64_t mode;
    uint64_t resolve;
};

struct bench_statx_timestamp {
    int64_t tv_sec;
    uint32_t tv_nsec;
    int32_t reserved;
};

struct bench_statx {
    uint32_t stx_mask;
    uint32_t stx_blksize;
    uint64_t stx_attributes;
    uint32_t stx_nlink;
    uint32_t stx_uid;
    uint32_t stx_gid;
    uint16_t stx_mode;
    uint16_t spare0[1];
    uint64_t stx_ino;
    uint64_t stx_size;
    uint64_t stx_blocks;
    uint64_t stx_attributes_mask;
    struct bench_statx_timestamp stx_atime;
    struct bench_statx_timestamp stx_btime;
    struct bench_statx_timestamp stx_ctime;
    struct bench_statx_timestamp stx_mtime;
    uint32_t stx_rdev_major;
    uint32_t stx_rdev_minor;
    uint32_t stx_dev_major;
    uint32_t stx_dev_minor;
    uint64_t stx_mnt_id;
    uint32_t stx_dio_mem_align;
    uint32_t stx_dio_offset_align;
    uint64_t spare3[12];
};

static inline long raw_syscall6(long nr, long a0, long a1, long a2,
                                long a3, long a4, long a5)
{
#if defined(__aarch64__)
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory", "cc");
    return x0;
#else
    long ret = syscall(nr, a0, a1, a2, a3, a4, a5);
    return ret < 0 ? -errno : ret;
#endif
}

enum bench_op {
    OP_NEWFSTATAT = 0,
    OP_STATX,
    OP_FACCESSAT,
    OP_FACCESSAT2,
    OP_OPENAT,
    OP_OPENAT2,
    OP_READLINKAT,
    OP_FSTAT,
    OP_GETTID,
    OP_COUNT
};

static const char *const op_names[OP_COUNT] = {
    "newfstatat",
    "statx",
    "faccessat",
    "faccessat2",
    "openat",
    "openat2",
    "readlinkat",
    "fstat",
    "gettid",
};

struct bench_ctx {
    const char *path;
    int existing_fd;
    struct stat st;
    struct bench_statx stx;
    struct bench_open_how how;
    char linkbuf[128];
    int open_flags;
    int is_existing;
};

static long run_op_once(enum bench_op op, struct bench_ctx *ctx)
{
    switch (op) {
    case OP_NEWFSTATAT:
        return raw_syscall6(__NR_newfstatat, AT_FDCWD, (long)ctx->path,
                            (long)&ctx->st, 0, 0, 0);
    case OP_STATX:
#ifdef __NR_statx
        return raw_syscall6(__NR_statx, AT_FDCWD, (long)ctx->path,
                            0, STATX_BASIC_STATS, (long)&ctx->stx, 0);
#else
        return -ENOSYS;
#endif
    case OP_FACCESSAT:
        return raw_syscall6(__NR_faccessat, AT_FDCWD, (long)ctx->path,
                            F_OK, 0, 0, 0);
    case OP_FACCESSAT2:
#ifdef __NR_faccessat2
        return raw_syscall6(__NR_faccessat2, AT_FDCWD, (long)ctx->path,
                            F_OK, 0, 0, 0);
#else
        return -ENOSYS;
#endif
    case OP_OPENAT:
        return raw_syscall6(__NR_openat, AT_FDCWD, (long)ctx->path,
                            ctx->open_flags, 0, 0, 0);
    case OP_OPENAT2:
#ifdef __NR_openat2
        return raw_syscall6(__NR_openat2, AT_FDCWD, (long)ctx->path,
                            (long)&ctx->how, (long)sizeof(ctx->how), 0, 0);
#else
        return -ENOSYS;
#endif
    case OP_READLINKAT:
        return raw_syscall6(__NR_readlinkat, AT_FDCWD, (long)ctx->path,
                            (long)ctx->linkbuf, (long)sizeof(ctx->linkbuf), 0, 0);
    case OP_FSTAT:
#ifdef __NR_fstat
        if (ctx->existing_fd >= 0) {
            return raw_syscall6(__NR_fstat, ctx->existing_fd,
                                (long)&ctx->st, 0, 0, 0, 0);
        }
#endif
        return -EBADF;
    case OP_GETTID:
        return raw_syscall6(__NR_gettid, 0, 0, 0, 0, 0, 0);
    default:
        return -EINVAL;
    }
}

static inline uint64_t now_ns(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static int cmp_double(const void *lhs, const void *rhs)
{
    double first = *(const double *)lhs;
    double second = *(const double *)rhs;
    if (first < second) {
        return -1;
    }
    if (first > second) {
        return 1;
    }
    return 0;
}

static double percentile_sorted(const double *vals, size_t count, double frac)
{
    if (count == 0) {
        return 0.0;
    }
    double pos = frac * (double)(count - 1);
    size_t idx = (size_t)pos;
    double rem = pos - (double)idx;
    if (idx + 1 >= count) {
        return vals[count - 1];
    }
    return vals[idx] + rem * (vals[idx + 1] - vals[idx]);
}

struct op_stats {
    int active;
    long sample_ret;
    uint64_t total_ns;
    uint64_t total_calls;
    double mean_ns;
    double median_ns;
    double p95_ns;
    double min_ns;
    double max_ns;
};

static volatile long g_sink;

static void run_suite(const char *label, struct bench_ctx *ctx,
                      size_t warmup, size_t iters, size_t rounds, size_t chunk)
{
    size_t chunks_per_round = iters / chunk;
    if (chunks_per_round == 0) {
        chunks_per_round = 1;
        chunk = iters;
    }
    size_t total_samples = rounds * chunks_per_round;
    double *samples[OP_COUNT];
    struct op_stats stats[OP_COUNT];
    size_t op_idx;

    memset(stats, 0, sizeof(stats));
    memset(samples, 0, sizeof(samples));

    for (op_idx = 0; op_idx < OP_COUNT; op_idx++) {
        if (!ctx->is_existing && op_idx == OP_FSTAT) {
            continue;
        }
        stats[op_idx].sample_ret = run_op_once((enum bench_op)op_idx, ctx);
        if (stats[op_idx].sample_ret == -ENOSYS) {
            continue;
        }
        if (op_idx == OP_OPENAT || op_idx == OP_OPENAT2) {
            if (stats[op_idx].sample_ret >= 0) {
                close((int)stats[op_idx].sample_ret);
                fprintf(stderr,
                        "warning: %s on %s unexpectedly opened fd (%ld), skipping to avoid close overhead\n",
                        op_names[op_idx], ctx->path, stats[op_idx].sample_ret);
                continue;
            }
        }
        stats[op_idx].active = 1;
        samples[op_idx] = (double *)calloc(total_samples, sizeof(double));
        if (!samples[op_idx]) {
            fprintf(stderr, "calloc failed\n");
            exit(2);
        }
    }

    for (op_idx = 0; op_idx < OP_COUNT; op_idx++) {
        long acc = 0;
        size_t iter;
        if (!stats[op_idx].active) {
            continue;
        }
        for (iter = 0; iter < warmup; iter++) {
            acc += run_op_once((enum bench_op)op_idx, ctx);
        }
        g_sink += acc;
    }

    for (size_t round = 0; round < rounds; round++) {
        for (size_t cidx = 0; cidx < chunks_per_round; cidx++) {
            size_t sample_idx = round * chunks_per_round + cidx;
            size_t rot = (round + cidx) % OP_COUNT;
            for (size_t step = 0; step < OP_COUNT; step++) {
                size_t cur = (rot + step) % OP_COUNT;
                long acc = 0;
                uint64_t t0, t1, dt;
                if (!stats[cur].active) {
                    continue;
                }
                t0 = now_ns();
                for (size_t j = 0; j < chunk; j++) {
                    acc += run_op_once((enum bench_op)cur, ctx);
                }
                t1 = now_ns();
                g_sink += acc;
                dt = t1 - t0;
                stats[cur].total_ns += dt;
                stats[cur].total_calls += chunk;
                samples[cur][sample_idx] = (double)dt / (double)chunk;
            }
        }
    }

    printf("\n[%s] path=%s calls_per_round=%zu rounds=%zu chunk=%zu total_calls=%zu\n",
           label, ctx->path, chunks_per_round * chunk, rounds, chunk,
           chunks_per_round * chunk * rounds);
    printf("%-12s %8s %14s %10s %10s %10s %10s %10s\n",
           "syscall", "ret", "total_ns", "mean_ns", "p50_ns", "p95_ns", "min_ns", "max_ns");

    for (op_idx = 0; op_idx < OP_COUNT; op_idx++) {
        if (!stats[op_idx].active) {
            continue;
        }
        qsort(samples[op_idx], total_samples, sizeof(double), cmp_double);
        stats[op_idx].mean_ns =
            (double)stats[op_idx].total_ns / (double)stats[op_idx].total_calls;
        stats[op_idx].median_ns = percentile_sorted(samples[op_idx], total_samples, 0.50);
        stats[op_idx].p95_ns = percentile_sorted(samples[op_idx], total_samples, 0.95);
        stats[op_idx].min_ns = samples[op_idx][0];
        stats[op_idx].max_ns = samples[op_idx][total_samples - 1];
        printf("%-12s %8ld %14llu %10.2f %10.2f %10.2f %10.2f %10.2f\n",
               op_names[op_idx],
               stats[op_idx].sample_ret,
               (unsigned long long)stats[op_idx].total_ns,
               stats[op_idx].mean_ns,
               stats[op_idx].median_ns,
               stats[op_idx].p95_ns,
               stats[op_idx].min_ns,
               stats[op_idx].max_ns);
    }

    static const struct {
        enum bench_op lhs;
        enum bench_op rhs;
        const char *name;
    } pairs[] = {
        { OP_NEWFSTATAT, OP_STATX, "newfstatat/statx" },
        { OP_FACCESSAT, OP_STATX, "faccessat/statx" },
        { OP_FACCESSAT, OP_OPENAT, "faccessat/openat" },
        { OP_FACCESSAT, OP_FACCESSAT2, "faccessat/faccessat2" },
        { OP_NEWFSTATAT, OP_FSTAT, "newfstatat/fstat" },
        { OP_OPENAT, OP_OPENAT2, "openat/openat2" },
        { OP_NEWFSTATAT, OP_READLINKAT, "newfstatat/readlinkat" },
        { OP_FACCESSAT, OP_GETTID, "faccessat/gettid" },
        { OP_FACCESSAT2, OP_GETTID, "faccessat2/gettid" },
    };

    printf("%-22s %12s %12s %12s\n",
           "pair", "total_ratio", "p50_ratio", "p95_ratio");
    for (size_t pidx = 0; pidx < sizeof(pairs) / sizeof(pairs[0]); pidx++) {
        const struct op_stats *lhs = &stats[pairs[pidx].lhs];
        const struct op_stats *rhs = &stats[pairs[pidx].rhs];
        if (!lhs->active || !rhs->active || rhs->total_ns == 0 ||
            rhs->median_ns <= 0.0 || rhs->p95_ns <= 0.0) {
            continue;
        }
        printf("%-22s %12.4f %12.4f %12.4f\n",
               pairs[pidx].name,
               (double)lhs->total_ns / (double)rhs->total_ns,
               lhs->median_ns / rhs->median_ns,
               lhs->p95_ns / rhs->p95_ns);
    }

    for (op_idx = 0; op_idx < OP_COUNT; op_idx++) {
        free(samples[op_idx]);
    }
}

static long parse_long(const char *arg, const char *name)
{
    char *end = NULL;
    long val = strtol(arg, &end, 10);
    if (!end || *end != '\0') {
        fprintf(stderr, "invalid %s: %s\n", name, arg);
        exit(2);
    }
    return val;
}

static void usage(const char *prog)
{
    fprintf(stderr,
            "usage: %s [--iters N] [--rounds R] [--warmup W] [--chunk C]\n"
            "          [--cpu K] [--uid U] [--existing PATH] [--missing PATH]\n"
            "          [--only existing|missing] [--wait-stdin]\n",
            prog);
}

int main(int argc, char **argv)
{
    size_t iters = 50000;
    size_t rounds = 7;
    size_t warmup = 5000;
    size_t chunk = 100;
    int pin_cpu = -1;
    long target_uid = -1;
    int wait_stdin = 0;
    const char *only = NULL;
    const char *existing_path = "/system/bin/sh";
    const char *missing_path = "/system/bin/yusu_nonexistent_probe";
    int argi;

    for (argi = 1; argi < argc; argi++) {
        if (strcmp(argv[argi], "--iters") == 0 && argi + 1 < argc) {
            iters = (size_t)parse_long(argv[++argi], "iters");
        } else if (strcmp(argv[argi], "--rounds") == 0 && argi + 1 < argc) {
            rounds = (size_t)parse_long(argv[++argi], "rounds");
        } else if (strcmp(argv[argi], "--warmup") == 0 && argi + 1 < argc) {
            warmup = (size_t)parse_long(argv[++argi], "warmup");
        } else if (strcmp(argv[argi], "--chunk") == 0 && argi + 1 < argc) {
            chunk = (size_t)parse_long(argv[++argi], "chunk");
        } else if (strcmp(argv[argi], "--cpu") == 0 && argi + 1 < argc) {
            pin_cpu = (int)parse_long(argv[++argi], "cpu");
        } else if (strcmp(argv[argi], "--uid") == 0 && argi + 1 < argc) {
            target_uid = parse_long(argv[++argi], "uid");
        } else if (strcmp(argv[argi], "--existing") == 0 && argi + 1 < argc) {
            existing_path = argv[++argi];
        } else if (strcmp(argv[argi], "--missing") == 0 && argi + 1 < argc) {
            missing_path = argv[++argi];
        } else if (strcmp(argv[argi], "--only") == 0 && argi + 1 < argc) {
            only = argv[++argi];
        } else if (strcmp(argv[argi], "--wait-stdin") == 0) {
            wait_stdin = 1;
        } else {
            usage(argv[0]);
            return 2;
        }
    }

    if (iters == 0 || rounds == 0 || chunk == 0) {
        fprintf(stderr, "iters, rounds, and chunk must be > 0\n");
        return 2;
    }

    if (pin_cpu >= 0) {
        cpu_set_t set;
        CPU_ZERO(&set);
        CPU_SET(pin_cpu, &set);
        if (sched_setaffinity(0, sizeof(set), &set) != 0) {
            fprintf(stderr, "sched_setaffinity(cpu=%d) failed: %s\n",
                    pin_cpu, strerror(errno));
            return 1;
        }
    }

    if (target_uid >= 0) {
        uid_t uid = (uid_t)target_uid;
        gid_t gid = (gid_t)target_uid;
        if (raw_syscall6(__NR_setresgid, gid, gid, gid, 0, 0, 0) != 0) {
            fprintf(stderr, "setresgid(%u) failed\n", gid);
            return 1;
        }
        if (raw_syscall6(__NR_setresuid, uid, uid, uid, 0, 0, 0) != 0) {
            fprintf(stderr, "setresuid(%u) failed\n", uid);
            return 1;
        }
    }

    if (wait_stdin) {
        char line[32];
        printf("READY pid=%d uid=%u euid=%u cpu=%d\n",
               getpid(), getuid(), geteuid(), sched_getcpu());
        fflush(stdout);
        if (!fgets(line, sizeof(line), stdin)) {
            return 1;
        }
    }

    printf("ENV pid=%d uid=%u euid=%u gid=%u pin_cpu=%d cur_cpu=%d warmup=%zu\n",
           getpid(), getuid(), geteuid(), getgid(), pin_cpu, sched_getcpu(), warmup);

    if (!only || strcmp(only, "existing") == 0) {
        struct bench_ctx ctx;
        memset(&ctx, 0, sizeof(ctx));
        ctx.path = existing_path;
        ctx.open_flags = O_RDONLY | O_DIRECTORY;
        ctx.how.flags = (uint64_t)(O_RDONLY | O_DIRECTORY);
        ctx.is_existing = 1;
        ctx.existing_fd = (int)raw_syscall6(__NR_openat, AT_FDCWD,
                                            (long)existing_path,
                                            O_RDONLY, 0, 0, 0);
        if (ctx.existing_fd < 0) {
            fprintf(stderr, "open(%s) failed: %d\n", existing_path, ctx.existing_fd);
        }
        run_suite("existing", &ctx, warmup, iters, rounds, chunk);
        if (ctx.existing_fd >= 0) {
            close(ctx.existing_fd);
        }
    }

    if (!only || strcmp(only, "missing") == 0) {
        struct bench_ctx ctx;
        memset(&ctx, 0, sizeof(ctx));
        ctx.path = missing_path;
        ctx.open_flags = O_RDONLY | O_DIRECTORY;
        ctx.how.flags = (uint64_t)(O_RDONLY | O_DIRECTORY);
        ctx.is_existing = 0;
        ctx.existing_fd = -1;
        run_suite("missing", &ctx, warmup, iters, rounds, chunk);
    }

    return 0;
}
