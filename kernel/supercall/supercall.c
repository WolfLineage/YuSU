#include <linux/anon_inodes.h>
#include <linux/compiler.h>
#include <linux/cred.h>
#include <linux/err.h>
#include <linux/fdtable.h>
#include <linux/file.h>
#include <linux/fs.h>
#include <linux/kprobes.h>
#include <linux/pid.h>
#include <linux/rcupdate.h>
#include <linux/sched/signal.h>
#include <linux/sched/task.h>
#include <linux/slab.h>
#include <linux/syscalls.h>
#include <linux/task_work.h>
#include <linux/uaccess.h>
#include <linux/version.h>

#include "uapi/supercall.h"
#include "supercall/internal.h"
#include "manager/manager_identity.h"
#include "arch.h"
#include "util.h"
#include "hook/syscall_hook.h"
#include "infra/file_wrapper.h"
#include "policy/uid_policy.h"
#include "klog.h" // IWYU pragma: keep

struct ksu_driver_context {
    unsigned long permissions;
};

struct ksu_install_fd_tw {
    struct callback_head cb;
    int __user *outp;
};

static int anon_ksu_release(struct inode *inode, struct file *filp)
{
    kfree(filp->private_data);
    pr_info("ksu fd released\n");
    return 0;
}

static long anon_ksu_ioctl(struct file *filp, unsigned int cmd, unsigned long arg)
{
    return ksu_supercall_handle_ioctl(filp, cmd, (void __user *)arg);
}

static const struct file_operations anon_ksu_fops = {
    .owner = THIS_MODULE,
    .unlocked_ioctl = anon_ksu_ioctl,
    .compat_ioctl = anon_ksu_ioctl,
    .release = anon_ksu_release,
};

static int ksu_install_fd_with_permissions(unsigned int fd_flags, unsigned long permissions)
{
    struct ksu_driver_context *context;
    struct file *filp;
    const char *name;
    int fd;

    context = kzalloc(sizeof(*context), GFP_KERNEL);
    if (!context)
        return -ENOMEM;

    context->permissions = permissions;
    /* Keep /proc/<pid>/fd indistinguishable from stock anon inodes. */
    name = "[eventpoll]";

    fd = get_unused_fd_flags(fd_flags);
    if (fd < 0) {
        pr_err("ksu_install_fd: failed to get unused fd\n");
        kfree(context);
        return fd;
    }

    filp = anon_inode_getfile(name, &anon_ksu_fops, context, O_RDWR);
    if (IS_ERR(filp)) {
        pr_err("ksu_install_fd: failed to create anon inode file\n");
        put_unused_fd(fd);
        kfree(context);
        return PTR_ERR(filp);
    }

    fd_install(fd, filp);
    pr_info("ksu fd installed: %d for pid %d\n", fd, current->pid);
    return fd;
}

int ksu_install_fd(void)
{
    return ksu_install_fd_with_permissions(O_CLOEXEC, 0);
}

int ksu_install_su_fd(void)
{
    // This descriptor must be installed after the exec into ksud.
    return ksu_install_fd_with_permissions(O_CLOEXEC, KSU_DRIVER_PERMISSION_SU_SESSION);
}

bool ksu_is_su_session_fd(const struct file *filp)
{
    const struct ksu_driver_context *context = filp->private_data;

    return context && (context->permissions & KSU_DRIVER_PERMISSION_SU_SESSION);
}

long ksu_supercall_get_fd_info(const struct file *filp, void __user *arg)
{
    struct ksu_get_fd_info_cmd cmd = { 0 };
    const struct ksu_driver_context *context;

    if (!filp || filp->f_op != &anon_ksu_fops)
        return -ENOTTY;
    context = filp->private_data;
    if (!context)
        return -ENOTTY;
    cmd.permissions = (u32)context->permissions;
    cmd.reserved = 0;
    if (copy_to_user(arg, &cmd, sizeof(cmd)))
        return -EFAULT;
    return 0;
}

static void ksu_install_fd_tw_func(struct callback_head *cb)
{
    struct ksu_install_fd_tw *tw = container_of(cb, struct ksu_install_fd_tw, cb);
    int fd = ksu_install_fd();

    pr_info("[%d] install ksu fd: %d\n", current->pid, fd);
    if (copy_to_user(tw->outp, &fd, sizeof(fd))) {
        pr_err("install ksu fd reply err\n");
        ksu_close_fd(fd);
    }

    kfree(tw);
}

static void ksu_reboot_maybe_install_fd(const struct pt_regs *regs)
{
    int magic1 = (int)PT_REGS_SYSCALL_PARM1(regs);
    int magic2 = (int)PT_REGS_PARM2(regs);
    struct ksu_install_fd_tw *tw;
    unsigned long arg4;

    if (magic1 != KSU_INSTALL_MAGIC1 || magic2 != KSU_INSTALL_MAGIC2)
        return;

    // Hardening: only root or the crowned manager may obtain the driver fd.
    // Legitimate callers are ksud / ksuinit / preinit runner (root) and the
    // manager app itself. An arbitrary app reaching this path would otherwise
    // gain a supercall channel just by guessing the magic.
    if (!uid_eq(current_uid(), GLOBAL_ROOT_UID) && !is_manager())
        return;

    arg4 = (unsigned long)PT_REGS_SYSCALL_PARM4(regs);
    tw = kzalloc(sizeof(*tw), GFP_ATOMIC);
    if (!tw)
        return;

    tw->outp = (int __user *)arg4;
    tw->cb.func = ksu_install_fd_tw_func;

    if (task_work_add(current, &tw->cb, TWA_RESUME)) {
        kfree(tw);
        pr_warn("install fd add task_work failed\n");
    }
}

static syscall_fn_t ksu_reboot_syscall_orig;

static long __nocfi ksu_reboot_syscall_hook(const struct pt_regs *regs)
{
    ksu_reboot_maybe_install_fd(regs);
    if (ksu_reboot_syscall_orig)
        return ksu_reboot_syscall_orig(regs);
    return -ENOSYS;
}

static int reboot_handler_pre(struct kprobe *p, struct pt_regs *regs)
{
    struct pt_regs *real_regs = PT_REAL_REGS(regs);
    ksu_reboot_maybe_install_fd(real_regs);
    return 0;
}

static struct kprobe reboot_kp = {
    .symbol_name = REBOOT_SYMBOL,
    .pre_handler = reboot_handler_pre,
};

static bool reboot_syscall_hooked;
static bool reboot_kprobe_registered;

void __init ksu_supercalls_init(void)
{
    int rc;

    ksu_supercall_dump_commands();

    /*
     * Prefer patching the syscall table directly: sys_reboot is a cold path
     * and this removes the last resident kprobe. Older kernels without a
     * resolved sys_call_table keep the kprobe fallback.
     */
    if (ksu_syscall_table) {
        ksu_syscall_table_hook(__NR_reboot, (syscall_fn_t)ksu_reboot_syscall_hook, &ksu_reboot_syscall_orig);
        if (READ_ONCE(ksu_syscall_table[__NR_reboot]) == (syscall_fn_t)ksu_reboot_syscall_hook) {
            reboot_syscall_hooked = true;
            pr_info("reboot syscall table hook installed\n");
            return;
        }
        pr_warn("reboot syscall table hook did not take effect, falling back to kprobe\n");
        ksu_reboot_syscall_orig = NULL;
    }

    rc = register_kprobe(&reboot_kp);
    if (rc) {
        pr_err("reboot kprobe failed: %d\n", rc);
    } else {
        reboot_kprobe_registered = true;
        pr_info("reboot kprobe registered successfully\n");
    }
}

void __exit ksu_supercalls_exit(void)
{
    if (reboot_syscall_hooked) {
        ksu_syscall_table_unhook(__NR_reboot);
        reboot_syscall_hooked = false;
        ksu_reboot_syscall_orig = NULL;
    } else if (reboot_kprobe_registered) {
        unregister_kprobe(&reboot_kp);
        reboot_kprobe_registered = false;
    }
    ksu_supercall_cleanup_state();
}

static bool ksu_is_tracked_fd(const struct file *filp)
{
    return filp->f_op == &anon_ksu_fops || ksu_is_file_wrapper_file(filp) ||
           ksu_uid_policy_is_file(filp);
}

int ksu_collect_fd_holder_pids(__s32 *pids, u32 capacity)
{
    struct task_struct *task;
    u32 count = 0;

    rcu_read_lock();
    for_each_process(task) {
        struct files_struct *files;
        struct fdtable *fdt;
        unsigned int fd;
        bool holder = false;

        if ((task->flags & (PF_EXITING | PF_KTHREAD)) != 0)
            continue;

        task_lock(task);
        files = task->files;
        if (!files) {
            task_unlock(task);
            continue;
        }
        spin_lock(&files->file_lock);
        fdt = files_fdtable(files);
        for (fd = 0; fd < fdt->max_fds; fd++) {
            struct file *filp = READ_ONCE(fdt->fd[fd]);
            if (filp && ksu_is_tracked_fd(filp)) {
                holder = true;
                break;
            }
        }
        spin_unlock(&files->file_lock);
        task_unlock(task);

        if (holder) {
            if (pids && count < capacity)
                pids[count] = task->pid;
            count++;
        }
    }
    rcu_read_unlock();
    return (int)count;
}
