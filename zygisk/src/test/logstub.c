int __android_log_write(int prio, const char *tag, const char *text) { (void)prio; (void)tag; (void)text; return 0; }
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { (void)prio; (void)tag; (void)fmt; return 0; }
int __android_log_vprint(int prio, const char *tag, const char *fmt, void *ap) { (void)prio; (void)tag; (void)fmt; (void)ap; return 0; }
int __android_log_buf_write(int bufid, int prio, const char *tag, const char *text) { (void)bufid; (void)prio; (void)tag; (void)text; return 0; }
int __android_log_buf_print(int bufid, int prio, const char *tag, const char *fmt, ...) { (void)bufid; (void)prio; (void)tag; (void)fmt; return 0; }
void __android_log_assert(const char *cond, const char *tag, const char *fmt, ...) { (void)cond; (void)tag; (void)fmt; }
int __android_log_is_loggable(int prio, const char *tag, int default_prio) { (void)prio; (void)tag; return default_prio; }
