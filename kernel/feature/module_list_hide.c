// SPDX-License-Identifier: GPL-2.0-only
/*
 * Optional, reversible hiding of this module from /proc/modules.
 *
 * Requires resolved module_mutex and modules symbols so the list is only ever
 * modified under the kernel's module_mutex. If either symbol is unavailable the
 * handler is not registered and the feature reports unsupported (supported=0).
 */
#include <linux/errno.h>
#include <linux/list.h>
#include <linux/module.h>
#include <linux/mutex.h>
#include <linux/rcupdate.h>

#include "policy/feature.h"
#include "feature/module_list_hide.h"
#include "infra/symbol_resolver.h"
#include "klog.h" // IWYU pragma: keep

#ifdef MODULE

static struct mutex *ksu_module_mutex;
static struct list_head *ksu_modules_list;
static bool ksu_module_list_hidden;
/* Serializes hide/restore including the RCU grace period reinit window. */
static DEFINE_MUTEX(ksu_module_list_lock);

static int module_list_hide_get(u64 *value)
{
    *value = READ_ONCE(ksu_module_list_hidden) ? 1 : 0;
    return 0;
}

static int module_list_hide_set(u64 value)
{
    bool hide = value != 0;
    bool changed = false;

    if (!ksu_module_mutex || !ksu_modules_list)
        return -EOPNOTSUPP;

    mutex_lock(&ksu_module_list_lock);
    mutex_lock(ksu_module_mutex);
    if (hide && !ksu_module_list_hidden) {
        if (!list_empty(&THIS_MODULE->list)) {
            list_del_rcu(&THIS_MODULE->list);
            WRITE_ONCE(ksu_module_list_hidden, true);
            changed = true;
        }
    } else if (!hide && ksu_module_list_hidden) {
        if (list_empty(&THIS_MODULE->list))
            list_add_rcu(&THIS_MODULE->list, ksu_modules_list);
        WRITE_ONCE(ksu_module_list_hidden, false);
        changed = true;
    }
    mutex_unlock(ksu_module_mutex);
    if (hide && changed) {
        /* Readers of /proc/modules may still hold the old list entry. */
        synchronize_rcu();
        INIT_LIST_HEAD(&THIS_MODULE->list);
    }
    mutex_unlock(&ksu_module_list_lock);

    if (changed)
        pr_info("module_list_hide: %s\n", hide ? "enabled" : "disabled");
    return 0;
}

static const struct ksu_feature_handler module_list_hide_handler = {
    .feature_id = KSU_FEATURE_MODULE_LIST_HIDE,
    .name = "module_list_hide",
    .get_handler = module_list_hide_get,
    .set_handler = module_list_hide_set,
};

void __init ksu_module_list_hide_init(void)
{
    ksu_module_mutex = (struct mutex *)find_kernel_symbol_exact("module_mutex");
    ksu_modules_list = (struct list_head *)find_kernel_symbol_exact("modules");
    if (!ksu_module_mutex || !ksu_modules_list) {
        pr_warn("module_list_hide: unresolved module_mutex=%px modules=%px, feature unsupported\n",
                ksu_module_mutex, ksu_modules_list);
        ksu_module_mutex = NULL;
        ksu_modules_list = NULL;
        return;
    }
    if (ksu_register_feature_handler(&module_list_hide_handler))
        pr_err("module_list_hide: register handler failed\n");
}

void __exit ksu_module_list_hide_exit(void)
{
    if (!ksu_module_mutex || !ksu_modules_list)
        return;

    ksu_restore_module_list();
    ksu_unregister_feature_handler(KSU_FEATURE_MODULE_LIST_HIDE);
}

void ksu_restore_module_list(void)
{
    if (!ksu_module_mutex || !ksu_modules_list)
        return;

    mutex_lock(&ksu_module_list_lock);
    mutex_lock(ksu_module_mutex);
    if (ksu_module_list_hidden) {
        if (list_empty(&THIS_MODULE->list))
            list_add_rcu(&THIS_MODULE->list, ksu_modules_list);
        WRITE_ONCE(ksu_module_list_hidden, false);
        pr_info("module_list_hide: restored module list entry\n");
    }
    mutex_unlock(ksu_module_mutex);
    mutex_unlock(&ksu_module_list_lock);
}

#else /* !MODULE */

void __init ksu_module_list_hide_init(void)
{
}

void __exit ksu_module_list_hide_exit(void)
{
}

void ksu_restore_module_list(void)
{
}

#endif
