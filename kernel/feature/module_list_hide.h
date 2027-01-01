#ifndef __KSU_H_MODULE_LIST_HIDE
#define __KSU_H_MODULE_LIST_HIDE

void ksu_module_list_hide_init(void);
void ksu_module_list_hide_exit(void);
/* Reinserts THIS_MODULE into the modules list (no-op if not hidden). */
void ksu_restore_module_list(void);

#endif // __KSU_H_MODULE_LIST_HIDE
