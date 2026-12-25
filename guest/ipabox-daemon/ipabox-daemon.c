// SPDX-License-Identifier: GPL-3.0-or-later

// IpaBox guest daemon: handles direct app launch, foreground exit/crash monitoring,
// uninstall control, photo import, and orientation-lock commands over
// /private/var/mobile/Media/IpaBoxControl while upstream idroid-installd handles IPA/Sileo installs.
//
// Written in pure C99 + global blocks against Objective-C / C runtime symbols so it
// cross-compiles cleanly from Linux/WSL using Clang + ld64.lld as well as macOS Xcode.

#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// Darwin arm64 ABI constants (verified against iDroid kernel/darwin.h).
#define DARWIN_O_RDONLY 0
#define DARWIN_O_WRONLY 1
#define DARWIN_O_RDWR 2
#define DARWIN_O_APPEND 0x8
#define DARWIN_O_NONBLOCK 0x4
#define DARWIN_O_CREAT 0x200
#define DARWIN_O_TRUNC 0x400
#define DARWIN_O_CLOEXEC 0x1000000
#define DARWIN_F_OK 0
#define DARWIN_EINTR 4
#define DARWIN_RTLD_LAZY 1
#define DARWIN_RTLD_NOW 2
#define DARWIN_RTLD_DEFAULT ((void*)(intptr_t)-2)
#define DARWIN_WNOHANG 1
#define DARWIN_SIGKILL 9
#define DARWIN_WSTATUS(x) ((x) & 0177)
#define DARWIN_WIFEXITED(x) (DARWIN_WSTATUS(x) == 0)
#define DARWIN_WEXITSTATUS(x) (((x) >> 8) & 0xff)
#define DARWIN_QOS_CLASS_USER_INITIATED 0x19
#define DARWIN_CLOCK_REALTIME 0
#define DARWIN_CLOCK_MONOTONIC 6
#define DARWIN_DISPATCH_TIME_NOW 0ULL
#define CF_STRING_ENCODING_UTF8 0x08000100u

// libSystem C / POSIX / dispatch / dyld declarations.
extern int access(const char* path, int amode);
extern int chmod(const char* path, uint16_t mode);
extern int close(int fd);
extern void* dlopen(const char* path, int mode);
extern void* dlsym(void* handle, const char* symbol);
extern int* __error(void);
extern void free(void* ptr);
extern void* malloc(size_t size);
extern int memcmp(const void* s1, const void* s2, size_t n);
extern void* memcpy(void* dst, const void* src, size_t n);
extern void* memset(void* b, int c, size_t len);
extern int mkdir(const char* path, uint16_t mode);
extern int mkfifo(const char* path, uint16_t mode);
extern int open(const char* path, int oflag, ...);
extern long read(int fd, void* buf, size_t nbyte);
extern int rename(const char* oldpath, const char* newpath);
extern unsigned int sleep(unsigned int seconds);
extern int snprintf(char* str, size_t size, const char* format, ...);
extern int strcmp(const char* s1, const char* s2);
extern char* strerror(int errnum);
extern size_t strlen(const char* s);
extern int strncmp(const char* s1, const char* s2, size_t n);
extern int unlink(const char* path);
extern int usleep(unsigned int useconds);
extern int vsnprintf(char* str, size_t size, const char* format, va_list ap);
extern long write(int fd, const void* buf, size_t nbyte);

struct darwin_timespec {
  long tv_sec;
  long tv_nsec;
};

extern void* dispatch_get_global_queue(long identifier, unsigned long flags);
extern void* dispatch_queue_create(const char* label, void* attr);
extern void dispatch_async_f(void* queue, void* context, void (*work)(void*));
extern void* dispatch_semaphore_create(long value);
extern long dispatch_semaphore_signal(void* dsema);
extern long dispatch_semaphore_wait(void* dsema, uint64_t timeout);
extern uint64_t dispatch_time(uint64_t when, int64_t delta);
extern int clock_gettime(int clk_id, struct darwin_timespec* tp);
extern int posix_spawn(int* pid, const char* path, const void* file_actions, const void* attrp,
                       char* const argv[], char* const envp[]);
extern int waitpid(int pid, int* stat_loc, int options);
extern int kill(int pid, int sig);
extern char*** _NSGetEnviron(void);
extern uint32_t notify_post(const char* name);
extern uint32_t notify_register_dispatch(const char* name, int* out_token, void* queue, void* handler);

// libobjc declarations.
extern void* objc_getClass(const char* name);
extern void* sel_registerName(const char* name);
extern void objc_msgSend(void);  // Always cast to exact function pointer before calling!
extern void* objc_autoreleasePoolPush(void);
extern void objc_autoreleasePoolPop(void* pool);
extern unsigned char objc_opt_isKindOfClass(void* obj, void* cls);

// CoreFoundation / Foundation declarations.
extern void* CFStringCreateWithCString(const void* alloc, const char* cStr, uint32_t encoding);
extern unsigned char CFStringGetCString(const void* theString, char* buffer, long bufferSize,
                                        uint32_t encoding);
extern void CFRelease(const void* cf);
extern void* NSClassFromString(void* aClassName);

static const char kInboxWake[] = "/private/var/mobile/Media/iDroidInbox/.wake";
static const char kPhotoInboxPath[] = "/private/var/mobile/Media/IpaBoxPhotoInbox";
static const char kControlDir[] = "/private/var/mobile/Media/IpaBoxControl";
static const char kControlWake[] = "/private/var/mobile/Media/IpaBoxControl/.wake";
static const char kBackAskFifo[] = "/private/var/mobile/Media/IpaBoxControl/.back-ask";
static const char kBackAnsFifo[] = "/private/var/mobile/Media/IpaBoxControl/.back-ans";
static const char kLastLaunchPath[] = "/private/var/mobile/Media/IpaBoxControl/.last-launch";
static const char kLastLaunchPart[] = "/private/var/mobile/Media/IpaBoxControl/.last-launch.part";
static const char kForegroundPath[] = "/private/var/mobile/Media/IpaBoxControl/.foreground";
static const char kForegroundPart[] = "/private/var/mobile/Media/IpaBoxControl/.foreground.part";
static const char kPhotoResultPath[] = "/private/var/mobile/Media/IpaBoxControl/.photo-import";
static const char kPhotoResultPart[] = "/private/var/mobile/Media/IpaBoxControl/.photo-import.part";
static const char kUninstallResultPath[] = "/private/var/mobile/Media/IpaBoxControl/.uninstall-result";
static const char kUninstallResultPart[] = "/private/var/mobile/Media/IpaBoxControl/.uninstall-result.part";
static const char kNowPlayingPath[] = "/private/var/mobile/Media/IpaBoxControl/.now-playing.json";
static const char kNowPlayingPart[] = "/private/var/mobile/Media/IpaBoxControl/.now-playing.json.part";
static const char kNowPlayingArtPath[] = "/private/var/mobile/Media/IpaBoxControl/.now-playing-art";
static const char kNowPlayingArtPart[] = "/private/var/mobile/Media/IpaBoxControl/.now-playing-art.part";
static const char kPendingUninstallsPath[] = "/private/var/mobile/Media/IpaBoxControl/.pending-uninstalls";
static const char kPendingUninstallsWork[] = "/private/var/mobile/Media/IpaBoxControl/.pending-uninstalls.work";
static const char kHomeReady[] = "/private/var/idroid/home-ready";
static const char kDaemonLogPath[] = "/private/var/mobile/Media/IpaBoxControl/.daemon.log";
static const char kSelf[] = "/usr/libexec/ipabox-daemon";
static const char kOrientationHelper[] = "--orientation-lock";
static const char kOrientationLockDev[] = "/dev/idroid-orientation-lock";

static void* g_orient_queue = NULL;
static volatile int g_fbs_done = 0;
static volatile int g_fbs_ok = 0;
static char g_fbs_err[160];
static void* g_fbs_sem = NULL;
static void* g_layout_sem = NULL;

static volatile uint32_t g_watch_gen = 0;
static volatile int g_fbs_init_lock = 0;
static volatile int g_fbs_call_lock = 0;
static void* g_fbs_monitor = NULL;
static void* g_photo_queue = NULL;
static void* g_photo_pending_url = NULL;
static int g_photo_pending_is_video = 0;
static void* g_media_queue = NULL;
static volatile int g_media_initialized = 0;
static volatile int g_media_playing = 0;
static volatile int g_media_has_is_playing = 0;
static volatile int g_media_has_track = 0;
static volatile int g_media_refresh_pending = 0;
static volatile int64_t g_media_refresh_started_ms = 0;
static volatile int g_media_refresh_calls = 0;
static volatile int g_media_playing_cb_count = 0;
static volatile int g_media_info_cb_count = 0;
static int g_media_cb_warn_logged = 0;
static int g_media_playing_cb_logged = 0;
static int g_media_empty_logged = 0;
static char g_last_fg_bundle[256];
static uint64_t g_media_art_hash = 0;
static char g_media_last_log_sig[320];
static void* g_mr_handle = NULL;
static void (*g_mr_register_notifs)(void*) = NULL;
static void (*g_mr_get_info)(void*, void (^)(void*)) = NULL;
static void (*g_mr_get_playing)(void*, void (^)(unsigned char)) = NULL;
static unsigned char (*g_mr_send_command)(uint32_t, void*) = NULL;
static void (*g_mr_set_elapsed)(double) = NULL;
static void* g_uninstall_queue = NULL;
static volatile int g_launch_in_flight = 0;
static volatile int g_launch_completed = 0;
static volatile int g_ls_rebuilding = 0;
static void* g_mcm_sem = NULL;
static volatile int g_mcm_done = 0;
static volatile int g_mcm_ok = 0;
static char g_mcm_err[160];

struct uninstall_req {
  int is_rebuild;
  char bid[256];
};

struct watch_ctx {
  uint32_t gen;
  int from_home;  // 1: the Home Screen was frontmost when the open was issued (zoom transition)
  char bundle[256];
};

// Bumped by the FBSDisplayLayoutMonitor transition handler; logged with layout snapshots so
// launch transitions can be timed from the daemon log.
static volatile int g_layout_transitions = 0;

static void log_msg(const char* fmt, ...) {
  char buf[1024];
  int off = snprintf(buf, sizeof buf, "[ipabox-daemon] ");
  if (off < 0) off = 0;
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(buf + off, sizeof buf - (size_t)off - 2, fmt, ap);
  va_end(ap);
  int total = off + (n > 0 ? n : 0);
  if (total > (int)(sizeof buf - 2)) total = (int)(sizeof buf - 2);
  buf[total++] = '\n';
  (void)write(2, buf, (size_t)total);
  int lfd = open(kDaemonLogPath, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_APPEND | DARWIN_O_CLOEXEC,
                 0644);
  if (lfd >= 0) {
    (void)write(lfd, buf, (size_t)total);
    close(lfd);
  }
}

static inline void* sel(const char* name) { return sel_registerName(name); }

static inline void* msg0(void* obj, const char* s) {
  return obj ? ((void* (*)(void*, void*))objc_msgSend)(obj, sel(s)) : NULL;
}

static inline void* msg1(void* obj, const char* s, void* a) {
  return obj ? ((void* (*)(void*, void*, void*))objc_msgSend)(obj, sel(s), a) : NULL;
}

static inline void* msg2(void* obj, const char* s, void* a, void* b) {
  return obj ? ((void* (*)(void*, void*, void*, void*))objc_msgSend)(obj, sel(s), a, b) : NULL;
}

static inline bool msg_bool0(void* obj, const char* s) {
  return obj && (((unsigned char (*)(void*, void*))objc_msgSend)(obj, sel(s)) != 0);
}

static inline bool msg_bool1(void* obj, const char* s, void* a) {
  return obj && (((unsigned char (*)(void*, void*, void*))objc_msgSend)(obj, sel(s), a) != 0);
}

static inline uintptr_t msg_uint0(void* obj, const char* s) {
  return obj ? ((uintptr_t (*)(void*, void*))objc_msgSend)(obj, sel(s)) : 0;
}

static inline void* msg_at(void* obj, uintptr_t idx) {
  return obj ? ((void* (*)(void*, void*, uintptr_t))objc_msgSend)(obj, sel("objectAtIndex:"), idx)
             : NULL;
}

static void* ns_str(const char* cstr) {
  if (!cstr) return NULL;
  void* cls = objc_getClass("NSString");
  return ((void* (*)(void*, void*, const char*))objc_msgSend)(cls, sel("stringWithUTF8String:"),
                                                               cstr);
}

static const char* ns_utf8(void* ns) {
  if (!ns) return NULL;
  return ((const char* (*)(void*, void*))objc_msgSend)(ns, sel("UTF8String"));
}

static const char* ns_fs_path(void* ns) {
  if (!ns) return NULL;
  return ((const char* (*)(void*, void*))objc_msgSend)(ns, sel("fileSystemRepresentation"));
}

static void* cls_named(const char* name) {
  void* c = NSClassFromString(ns_str(name));
  return c ? c : objc_getClass(name);
}

static void* load_fbs_framework(void) {
  static void* handle = NULL;
  static int tried = 0;
  if (!tried) {
    handle = dlopen("/System/Library/PrivateFrameworks/FrontBoardServices.framework/FrontBoardServices",
                    DARWIN_RTLD_NOW);
    tried = 1;
  }
  return handle;
}

static void* load_rbs_framework(void) {
  static void* handle = NULL;
  static int tried = 0;
  if (!tried) {
    handle = dlopen("/System/Library/PrivateFrameworks/RunningBoardServices.framework/RunningBoardServices",
                    DARWIN_RTLD_NOW);
    tried = 1;
  }
  return handle;
}

static void* load_bks_framework(void) {
  static void* handle = NULL;
  static int tried = 0;
  if (!tried) {
    handle = dlopen("/System/Library/PrivateFrameworks/BackBoardServices.framework/BackBoardServices",
                    DARWIN_RTLD_NOW);
    tried = 1;
  }
  return handle;
}

static int open_wake_fifo(const char* wake_path) {
  unlink(wake_path);
  if (mkfifo(wake_path, 0666) != 0) {
    log_msg("mkfifo %s failed: %s", wake_path, strerror(*__error()));
  }
  chmod(wake_path, 0666);
  int fd = open(wake_path, DARWIN_O_RDWR | DARWIN_O_CLOEXEC);
  if (fd < 0) {
    log_msg("open wake fifo %s failed: %s", wake_path, strerror(*__error()));
  }
  return fd;
}

static void poke_inbox_wake(void) {
  int fd = open(kInboxWake, DARWIN_O_WRONLY | DARWIN_O_NONBLOCK | DARWIN_O_CLOEXEC);
  if (fd >= 0) {
    (void)write(fd, "1", 1);
    close(fd);
  }
}

static void* ax_springboard_server(void) {
  static int loaded = 0;
  if (!loaded) {
    loaded = 1;
    dlopen("/System/Library/PrivateFrameworks/AccessibilityUtilities.framework/AccessibilityUtilities",
           DARWIN_RTLD_LAZY);
  }
  void* cls = cls_named("AXSpringBoardServer");
  return msg_bool1(cls, "respondsToSelector:", sel("server")) ? msg0(cls, "server") : NULL;
}

static void* orientation_lock_queue(void) {
  if (!g_orient_queue) {
    void* q = dispatch_queue_create("dev.idroid.orientation-lock", NULL);
    if (!__sync_bool_compare_and_swap(&g_orient_queue, NULL, q)) {
      // Another thread already set g_orient_queue; no-op.
    }
  }
  return g_orient_queue;
}

static int orientation_lock_helper(const char* what) {
  void* server = ax_springboard_server();
  if (!msg_bool1(server, "respondsToSelector:", sel("isOrientationLocked"))) return 2;
  if (strcmp(what, "query") != 0) {
    bool want = strcmp(what, "lock") == 0;
    if (!msg_bool1(server, "respondsToSelector:", sel("setOrientationLocked:"))) return 2;
    if (msg_bool0(server, "isOrientationLocked") != want) {
      ((void (*)(void*, void*, unsigned char))objc_msgSend)(server, sel("setOrientationLocked:"),
                                                            want ? 1 : 0);
      for (int i = 0; i < 20 && msg_bool0(server, "isOrientationLocked") != want; ++i) {
        usleep(50000);
      }
    }
  }
  return msg_bool0(server, "isOrientationLocked") ? 1 : 0;
}

static int run_orientation_helper(const char* what) {
  char* argv[] = {(char*)kSelf, (char*)kOrientationHelper, (char*)what, NULL};
  int pid = 0;
  int err = posix_spawn(&pid, kSelf, NULL, NULL, argv, *_NSGetEnviron());
  if (err != 0) {
    log_msg("orientation-lock helper: %s", strerror(err));
    return -1;
  }
  int status = 0;
  for (int waited = 0;; waited += 20) {
    int r = waitpid(pid, &status, DARWIN_WNOHANG);
    if (r == pid) break;
    if (r < 0 && *__error() != DARWIN_EINTR) return -1;
    if (waited >= 5000) {
      kill(pid, DARWIN_SIGKILL);
      while (waitpid(pid, &status, 0) < 0 && *__error() == DARWIN_EINTR) {}
      log_msg("orientation-lock helper: no answer");
      return -1;
    }
    usleep(20000);
  }
  return DARWIN_WIFEXITED(status) && DARWIN_WEXITSTATUS(status) <= 1 ? DARWIN_WEXITSTATUS(status)
                                                                    : -1;
}

static void report_orientation_lock(bool locked) {
  int fd = open(kOrientationLockDev, DARWIN_O_WRONLY | DARWIN_O_CLOEXEC);
  if (fd < 0) {
    log_msg("orientation-lock: %s", strerror(*__error()));
    return;
  }
  const char* val = locked ? "1\n" : "0\n";
  long n = write(fd, val, 2);
  int err = *__error();
  close(fd);
  if (n != 2) {
    log_msg("orientation-lock write: %s", strerror(err));
    return;
  }
}

static void set_orient_lock_work(void* ctx) {
  const char* what = (const char*)ctx;
  void* pool = objc_autoreleasePoolPush();
  int locked = run_orientation_helper(what);
  if (locked >= 0) report_orientation_lock(locked == 1);
  objc_autoreleasePoolPop(pool);
}

static const char* ns_err_desc(void* err) {
  if (!err) return "unknown error";
  const char* s = ns_utf8(msg0(err, "localizedDescription"));
  return s ? s : "unknown error";
}

static void write_status_file(const char* part_path, const char* final_path, const char* status,
                              const char* bundle_id, const char* detail) {
  char line[512];
  int n = snprintf(line, sizeof line, "%s %s %s\n", status, bundle_id, detail ? detail : "");
  if (n <= 0) return;
  if (n > (int)(sizeof line - 1)) n = (int)(sizeof line - 1);
  int fd = open(part_path, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_TRUNC | DARWIN_O_CLOEXEC,
                0644);
  if (fd >= 0) {
    (void)write(fd, line, (size_t)n);
    close(fd);
    rename(part_path, final_path);
  }
}

static void write_last_launch(const char* status, const char* bundle_id, const char* detail) {
  write_status_file(kLastLaunchPart, kLastLaunchPath, status, bundle_id, detail);
}

static void write_foreground(const char* status, const char* bundle_id, const char* detail) {
  write_status_file(kForegroundPart, kForegroundPath, status, bundle_id, detail);
}

// Queries frontmost iOS UI application bundle ID.
// Returns:
//   1: a non-SpringBoard app is frontmost (`out` holds its bundle ID)
//   0: SpringBoard / Home Screen is frontmost
//  -1: monitor APIs unavailable
static bool try_open_with_ls(const char* bundle_id);
static bool try_open_with_fbs(const char* bundle_id, int* fbs_avail);

static bool is_springboard_bundle(const char* bid) {
  static const char kSb[] = "com.apple.springboard";
  if (!bid || !bid[0]) return true;
  for (size_t i = 0; kSb[i] != '\0'; ++i) {
    char c = bid[i];
    if (c >= 'A' && c <= 'Z') c = (char)(c + ('a' - 'A'));
    if (c != kSb[i]) return false;
  }
  char next = bid[sizeof(kSb) - 1];
  return next == '\0' || next == '.';
}

static int64_t monotonic_ms(void) {
  struct darwin_timespec ts;
  ts.tv_sec = 0;
  ts.tv_nsec = 0;
  clock_gettime(DARWIN_CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000L);
}

static void* ensure_semaphore(void* volatile* slot) {
  void* s = *slot;
  if (!s) {
    void* created = dispatch_semaphore_create(0);
    if (created && !__sync_bool_compare_and_swap(slot, NULL, created)) {
      // Another thread stored first; keep the winner.
    }
    s = *slot;
  }
  return s;
}

static void (^const kLayoutTransition)(void*, void*, void*) =
    ^(void* monitor, void* layout, void* transition) {
      (void)monitor;
      (void)layout;
      (void)transition;
      __sync_add_and_fetch(&g_layout_transitions, 1);
      void* s = g_layout_sem;
      if (s) dispatch_semaphore_signal(s);
    };

static int query_frontmost_bundle(char* out, size_t cap) {
  if (cap > 0) out[0] = '\0';
  load_fbs_framework();
  ensure_semaphore(&g_layout_sem);
  if (!g_fbs_monitor) {
    while (__sync_lock_test_and_set(&g_fbs_init_lock, 1) != 0) {
      usleep(1000);
    }
    if (!g_fbs_monitor) {
      void* mon_cls = cls_named("FBSDisplayLayoutMonitor");
      void* cfg_cls = cls_named("FBSDisplayLayoutMonitorConfiguration");
      if (mon_cls && cfg_cls) {
        void* cfg = msg0(cfg_cls, "configurationForDefaultMainDisplayMonitor");
        if (cfg) {
          if (msg_bool1(cfg, "respondsToSelector:", sel("setTransitionHandler:"))) {
            msg1(cfg, "setTransitionHandler:", (void*)kLayoutTransition);
          }
          void* mon = msg1(mon_cls, "monitorWithConfiguration:", cfg);
          if (mon) {
            msg0(mon, "retain");
            g_fbs_monitor = mon;
          }
        }
      }
    }
    __sync_lock_release(&g_fbs_init_lock);
  }
  if (g_fbs_monitor) {
    void* layout = msg0(g_fbs_monitor, "currentLayout");
    if (layout) {
      void* elements = msg0(layout, "elements");
      uintptr_t count = msg_uint0(elements, "count");
      void* sel_is_app = sel("isUIApplicationElement");
      void* sel_bid = sel("bundleIdentifier");
      for (uintptr_t i = 0; i < count; ++i) {
        void* el = msg_at(elements, i);
        if (!el) continue;
        if (!msg_bool1(el, "respondsToSelector:", sel_is_app) ||
            !msg_bool1(el, "respondsToSelector:", sel_bid)) {
          continue;
        }
        if (!msg_bool0(el, "isUIApplicationElement")) continue;
        const char* bid = ns_utf8(msg0(el, "bundleIdentifier"));
        if (bid && bid[0] && !is_springboard_bundle(bid)) {
          snprintf(out, cap, "%s", bid);
          return 1;
        }
      }
      return 0;
    }
  }

  typedef const void* (*sbs_frontmost_fn)(void);
  static sbs_frontmost_fn sbs_frontmost = NULL;
  static int sbs_tried = 0;
  if (!sbs_tried) {
    void* h = dlopen("/System/Library/PrivateFrameworks/SpringBoardServices.framework/SpringBoardServices",
                     DARWIN_RTLD_NOW);
    if (h) sbs_frontmost = (sbs_frontmost_fn)dlsym(h, "SBSCopyFrontmostApplicationDisplayIdentifier");
    sbs_tried = 1;
  }
  if (sbs_frontmost) {
    const void* cf_bid = sbs_frontmost();
    if (!cf_bid) return 0;
    bool got = CFStringGetCString(cf_bid, out, (long)cap, CF_STRING_ENCODING_UTF8) != 0;
    CFRelease(cf_bid);
    if (!got || !out[0] || is_springboard_bundle(out)) return 0;
    return 1;
  }
  return -1;
}

// Appends a compact description of the current display layout (one token per element:
// identifier|bundle|app-flag|level) to `out`. Diagnostics only: lets the daemon log show how
// SpringBoard publishes a launch transition (when the Home Screen element leaves the layout).
static void describe_layout(char* out, size_t cap) {
  if (cap == 0) return;
  out[0] = '\0';
  if (!g_fbs_monitor) return;
  void* layout = msg0(g_fbs_monitor, "currentLayout");
  if (!layout) {
    snprintf(out, cap, "<no layout>");
    return;
  }
  size_t used = 0;
  if (msg_bool1(layout, "respondsToSelector:", sel("transitionReason"))) {
    const char* why = ns_utf8(msg0(msg0(layout, "transitionReason"), "description"));
    int n = snprintf(out, cap, "reason=%s", why ? why : "-");
    if (n > 0) used = (size_t)n < cap ? (size_t)n : cap - 1;
  }
  void* elements = msg0(layout, "elements");
  uintptr_t count = msg_uint0(elements, "count");
  for (uintptr_t i = 0; i < count && used + 1 < cap; ++i) {
    void* el = msg_at(elements, i);
    if (!el) continue;
    const char* ident = msg_bool1(el, "respondsToSelector:", sel("identifier"))
                            ? ns_utf8(msg0(el, "identifier")) : NULL;
    const char* bid = msg_bool1(el, "respondsToSelector:", sel("bundleIdentifier"))
                          ? ns_utf8(msg0(el, "bundleIdentifier")) : NULL;
    int is_app = msg_bool1(el, "respondsToSelector:", sel("isUIApplicationElement")) &&
                 msg_bool0(el, "isUIApplicationElement");
    long level = msg_bool1(el, "respondsToSelector:", sel("level"))
                     ? (long)msg_uint0(el, "level") : -1L;
    int n = snprintf(out + used, cap - used, " [%s|%s|%d|%ld]", ident ? ident : "-",
                     bid ? bid : "-", is_app, level);
    if (n <= 0) break;
    used += (size_t)n;
    if (used >= cap) used = cap - 1;
  }
}

static void foreground_watch_work(void* ctx) {
  struct watch_ctx* w = (struct watch_ctx*)ctx;
  uint32_t my_gen = w ? w->gen : 0;
  int from_home = w ? w->from_home : 0;
  char target[256];
  if (w) {
    snprintf(target, sizeof target, "%s", w->bundle);
    free(w);
  } else {
    target[0] = '\0';
  }
  if (!target[0]) return;
  // Layout snapshots logged while the launch transition plays out (bounded).
  char diag_last[768];
  char diag_now[768];
  diag_last[0] = '\0';
  int diag_lines = 0;
  // Set once LEAVING was reported for the foreground app, cleared when it comes back.
  int leaving = 0;

  int64_t started_ms = monotonic_ms();
  int64_t last_sb_ms = 0;
  int64_t last_switch_ms = 0;
  long elapsed_ms = 0;
  int seen_fg = 0;
  int sb_streak = 0;
  int switch_streak = 0;
  int unknown_streak = 0;
  int retried_open = 0;
  char switch_bundle[256];
  switch_bundle[0] = '\0';
  void* lsem = ensure_semaphore(&g_layout_sem);

  for (;;) {
    if (g_watch_gen != my_gen) return;

    void* pool = objc_autoreleasePoolPush();
    char front[256];
    int rc = query_frontmost_bundle(front, sizeof front);
    objc_autoreleasePoolPop(pool);

    if (g_watch_gen != my_gen) return;
    int64_t now_ms = monotonic_ms();
    elapsed_ms = (long)(now_ms - started_ms);

    if (diag_lines < 24 && (elapsed_ms < 12000 || leaving)) {
      void* dpool = objc_autoreleasePoolPush();
      describe_layout(diag_now, sizeof diag_now);
      objc_autoreleasePoolPop(dpool);
      if (strcmp(diag_now, diag_last) != 0) {
        memcpy(diag_last, diag_now, sizeof diag_last);
        ++diag_lines;
        log_msg("layout +%ld ms tx=%d rc=%d %s", elapsed_ms,
                __sync_fetch_and_add(&g_layout_transitions, 0), rc, diag_now);
      }
    }

    if (rc == 1 && strcmp(front, target) == 0) {
      if (!seen_fg) {
        seen_fg = 1;
        // fg_home: SpringBoard is zooming the app out of the Home Screen; the host keeps its
        // cover up until that animation has finished so the Home Screen never shows.
        write_foreground("ACTIVE", target, from_home ? "fg_home" : "fg");
        snprintf(g_last_fg_bundle, sizeof g_last_fg_bundle, "%s", target);
        log_msg("app foreground: %s (%ld ms, from_home=%d)", target, elapsed_ms, from_home);
      } else if (leaving) {
        write_foreground("ACTIVE", target, "back");
        log_msg("app back in front: %s (%ld ms)", target, elapsed_ms);
      }
      leaving = 0;
      sb_streak = 0;
      last_sb_ms = 0;
      switch_streak = 0;
      switch_bundle[0] = '\0';
      last_switch_ms = 0;
      unknown_streak = 0;
    } else if (seen_fg && rc == 1 && front[0] && strcmp(front, target) != 0) {
      sb_streak = 0;
      last_sb_ms = 0;
      unknown_streak = 0;
      leaving = 0;
      if (strcmp(switch_bundle, front) != 0) {
        snprintf(switch_bundle, sizeof switch_bundle, "%s", front);
        switch_streak = 1;
        last_switch_ms = now_ms;
      } else if ((now_ms - last_switch_ms) >= 100) {
        switch_streak++;
        last_switch_ms = now_ms;
      }
      if (switch_streak >= 2) {
        if (g_watch_gen != my_gen) return;
        log_msg("app switched in iOS: %s -> %s (%ld ms)", target, switch_bundle, elapsed_ms);
        snprintf(target, sizeof target, "%s", switch_bundle);
        started_ms = now_ms;
        switch_bundle[0] = '\0';
        switch_streak = 0;
        last_switch_ms = 0;
        write_foreground("ACTIVE", target, "ios_switch");
        snprintf(g_last_fg_bundle, sizeof g_last_fg_bundle, "%s", target);
      }
    } else if (rc == 0) {
      switch_streak = 0;
      switch_bundle[0] = '\0';
      last_switch_ms = 0;
      if (last_sb_ms == 0 || (now_ms - last_sb_ms) >= 120) {
        sb_streak++;
        last_sb_ms = now_ms;
      }
      unknown_streak = 0;
      if (seen_fg && !leaving) {
        // First sight of the Home Screen after the app was in front: tell the host at once so
        // it hides the iOS layer while SpringBoard zooms back to the icons. EXITED follows once
        // this is confirmed; ACTIVE ... back if the app returns.
        char ms_buf[32];
        snprintf(ms_buf, sizeof ms_buf, "%ld", elapsed_ms);
        write_foreground("LEAVING", target, ms_buf);
        leaving = 1;
      }
      if (seen_fg && sb_streak >= 2) {
        char ms_buf[32];
        snprintf(ms_buf, sizeof ms_buf, "%ld", elapsed_ms);
        log_msg("app exited to SpringBoard: %s (%ld ms)", target, elapsed_ms);
        write_foreground("EXITED", target, ms_buf);
        return;
      }
      if (!seen_fg && !retried_open && elapsed_ms >= 1800 && sb_streak >= 3) {
        retried_open = 1;
        log_msg("retrying launch while still on SpringBoard: %s (%ld ms)", target, elapsed_ms);
        if (g_watch_gen != my_gen) return;
        if (!try_open_with_ls(target)) {
          int fbs_avail = 0;
          try_open_with_fbs(target, &fbs_avail);
        }
        if (g_watch_gen != my_gen) return;
        sb_streak = 0;
        last_sb_ms = 0;
      } else if (!seen_fg && elapsed_ms >= 9000 && sb_streak >= 3) {
        char ms_buf[32];
        snprintf(ms_buf, sizeof ms_buf, "%ld", elapsed_ms);
        log_msg("app failed to enter foreground: %s (%ld ms)", target, elapsed_ms);
        write_foreground("CRASHED", target, ms_buf);
        return;
      }
    } else if (rc == -1) {
      unknown_streak++;
      if (unknown_streak >= 15) {
        log_msg("foreground monitor unavailable for %s", target);
        return;
      }
    }

    int64_t wait_ms = (seen_fg && switch_streak == 0) ? 350LL : 40LL;
    if (lsem) {
      if (dispatch_semaphore_wait(lsem, dispatch_time(DARWIN_DISPATCH_TIME_NOW, wait_ms * 1000000LL)) == 0) {
        while (dispatch_semaphore_wait(lsem, DARWIN_DISPATCH_TIME_NOW) == 0) {}
        if (!seen_fg) usleep(15000);
      }
    } else {
      usleep((unsigned int)(wait_ms * 1000LL));
    }
  }
}

static void start_foreground_watch(const char* bundle_id, int from_home) {
  uint32_t gen = ++g_watch_gen;
  struct watch_ctx* w = (struct watch_ctx*)malloc(sizeof *w);
  if (!w) return;
  w->gen = gen;
  w->from_home = from_home;
  snprintf(w->bundle, sizeof w->bundle, "%s", bundle_id);
  write_foreground("LAUNCHING", bundle_id, "0");
  void* q = dispatch_get_global_queue(DARWIN_QOS_CLASS_USER_INITIATED, 0);
  dispatch_async_f(q, w, foreground_watch_work);
}

static void (^const kFbsCompletion)(void*, void*) = ^(void* process, void* error) {
  void* pool = objc_autoreleasePoolPush();
  (void)process;
  g_fbs_ok = (error == NULL) ? 1 : 0;
  if (error) {
    const char* desc = ns_err_desc(error);
    snprintf(g_fbs_err, sizeof g_fbs_err, "%s", desc ? desc : "fbs_error");
    log_msg("FBSOpenApplicationService error: %s", g_fbs_err);
  } else {
    g_fbs_err[0] = '\0';
  }
  objc_autoreleasePoolPop(pool);
  g_fbs_done = 1;
  void* sem = g_fbs_sem;
  if (sem) dispatch_semaphore_signal(sem);
};

static bool try_open_with_ls(const char* bundle_id) {
  void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
  if (!ws) return false;
  bool ok = msg_bool1(ws, "openApplicationWithBundleID:", ns_str(bundle_id));
  log_msg("LSApplicationWorkspace openApplicationWithBundleID(%s) -> %d", bundle_id, ok ? 1 : 0);
  return ok;
}

static bool try_open_with_fbs(const char* bundle_id, int* fbs_avail) {
  *fbs_avail = 0;
  load_fbs_framework();
  void* cls = cls_named("FBSOpenApplicationService");
  if (!cls) return false;
  void* svc = msg0(cls, "serviceWithDefaultShellEndpoint");
  if (!svc) return false;
  *fbs_avail = 1;
  while (__sync_lock_test_and_set(&g_fbs_call_lock, 1) != 0) {
    usleep(1000);
  }
  g_fbs_done = 0;
  g_fbs_ok = 0;
  snprintf(g_fbs_err, sizeof g_fbs_err, "fbs_timeout");
  void* bid_ns = ns_str(bundle_id);
  void* sem = ensure_semaphore(&g_fbs_sem);
  if (sem) {
    while (dispatch_semaphore_wait(sem, DARWIN_DISPATCH_TIME_NOW) == 0) {}
  }
  ((void (*)(void*, void*, void*, void*, void (^)(void*, void*)))objc_msgSend)(
      svc, sel("openApplication:withOptions:completion:"), bid_ns, NULL, kFbsCompletion);
  if (sem) {
    dispatch_semaphore_wait(sem, dispatch_time(DARWIN_DISPATCH_TIME_NOW, 3000000000LL));
  } else {
    for (int i = 0; i < 60 && !g_fbs_done; ++i) usleep(50000);
  }
  bool ok = (g_fbs_done && g_fbs_ok);
  log_msg("FBSOpenApplicationService(%s) -> done=%d ok=%d", bundle_id, g_fbs_done, g_fbs_ok);
  __sync_lock_release(&g_fbs_call_lock);
  return ok;
}

static bool try_open_with_sbs(const char* bundle_id) {
  typedef int (*sbs_launch_fn)(const void* bundle_id_cf, unsigned char suspended);
  static sbs_launch_fn fn = NULL;
  static int tried = 0;
  if (!tried) {
    void* h = dlopen("/System/Library/PrivateFrameworks/SpringBoardServices.framework/SpringBoardServices",
                     DARWIN_RTLD_NOW);
    if (h) fn = (sbs_launch_fn)dlsym(h, "SBSLaunchApplicationWithIdentifier");
    tried = 1;
  }
  if (!fn) return false;
  const void* cf_bid = CFStringCreateWithCString(NULL, bundle_id, CF_STRING_ENCODING_UTF8);
  if (!cf_bid) return false;
  int rc = fn(cf_bid, 0);
  CFRelease(cf_bid);
  log_msg("SBSLaunchApplicationWithIdentifier(%s) -> %d", bundle_id, rc);
  return rc == 0;
}

static bool is_apple_bundle_id(const char* bundle_id) {
  return bundle_id && strncmp(bundle_id, "com.apple.", 10) == 0;
}

static void wait_for_launch_idle(int max_ms) {
  for (int waited = 0; waited < max_ms && __sync_fetch_and_add(&g_launch_in_flight, 0) > 0;
       waited += 200) {
    usleep(200000);
  }
}

static void wait_for_ls_rebuild_idle(const char* bundle_id, int max_ms) {
  if (__sync_fetch_and_add(&g_ls_rebuilding, 0) <= 0) return;
  log_msg("waiting for LaunchServices rebuild before launching %s", bundle_id ? bundle_id : "");
  for (int waited = 0; waited < max_ms && __sync_fetch_and_add(&g_ls_rebuilding, 0) > 0;
       waited += 250) {
    usleep(250000);
  }
}

static void wait_boot_launch_grace_window(void) {
  int settle_ms = -1;
  for (int waited = 0; waited < 15000; waited += 200) {
    if (__sync_fetch_and_add(&g_launch_in_flight, 0) > 0) {
      settle_ms = 0;
    } else if (__sync_fetch_and_add(&g_launch_completed, 0) > 0) {
      if (settle_ms < 0) settle_ms = 0;
      settle_ms += 200;
      if (settle_ms >= 2000) break;
    }
    usleep(200000);
  }
  wait_for_launch_idle(20000);
}

static void launch_bundle_id_inner(const char* bundle_id) {
  for (int i = 0; i < 600 && access(kHomeReady, DARWIN_F_OK) != 0; ++i) {
    usleep(100000);
  }
  void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
  if (ws && !msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id))) {
    log_msg("%s not registered yet; waking inbox installer", bundle_id);
    poke_inbox_wake();
    for (int wait = 0; wait < 10 && !msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id)); ++wait) {
      usleep(250000);
    }
  }

  // Sample what is in front before the open is issued: from the Home Screen SpringBoard plays
  // its icon zoom (the Home Screen stays visible around the app for the whole animation), from
  // another app it does not.
  char pre_front[256];
  int pre_rc = query_frontmost_bundle(pre_front, sizeof pre_front);
  int from_home = (pre_rc == 0) ? 1 : 0;
  log_msg("launch %s: frontmost before open rc=%d %s", bundle_id, pre_rc,
          pre_rc == 1 ? pre_front : (pre_rc == 0 ? "(home)" : "(unknown)"));

  // Start layout watch before synchronous open calls so ACTIVE reports as soon as
  // the app reaches frontmost without waiting for lsd/FBS completion replies.
  start_foreground_watch(bundle_id, from_home);

  wait_for_ls_rebuild_idle(bundle_id, 15000);

  for (int attempt = 0; attempt < 2; ++attempt) {
    if (attempt > 0) {
      if (__sync_fetch_and_add(&g_ls_rebuilding, 0) > 0) {
        wait_for_ls_rebuild_idle(bundle_id, 10000);
      } else {
        usleep(200000);
      }
    }
    if (try_open_with_ls(bundle_id)) {
      write_last_launch("OK", bundle_id, "ls");
      return;
    }
    int fbs_avail = 0;
    if (try_open_with_fbs(bundle_id, &fbs_avail)) {
      write_last_launch("OK", bundle_id, "fbs");
      return;
    }
    if (fbs_avail && attempt == 1) {
      ++g_watch_gen;
      write_last_launch("FAIL", bundle_id, g_fbs_err[0] ? g_fbs_err : "fbs_failed");
      return;
    }
  }

  if (try_open_with_sbs(bundle_id)) {
    write_last_launch("OK", bundle_id, "sbs");
    return;
  }
  ++g_watch_gen;
  write_last_launch("FAIL", bundle_id, "open_failed");
}

static void launch_bundle_id(const char* bundle_id) {
  __sync_add_and_fetch(&g_launch_in_flight, 1);
  launch_bundle_id_inner(bundle_id);
  __sync_sub_and_fetch(&g_launch_in_flight, 1);
  __sync_add_and_fetch(&g_launch_completed, 1);
}

static int rbs_process_is_running(const char* bundle_id) {
  if (!bundle_id || !bundle_id[0]) return 0;
  load_rbs_framework();
  void* pred_cls = cls_named("RBSProcessPredicate");
  void* handle_cls = cls_named("RBSProcessHandle");
  if (!pred_cls || !handle_cls) return -1;
  void* s_pred = sel("predicateMatchingBundleIdentifier:");
  void* s_handle = sel("handleForPredicate:error:");
  if (!msg_bool1(pred_cls, "respondsToSelector:", s_pred) ||
      !msg_bool1(handle_cls, "respondsToSelector:", s_handle)) {
    return -1;
  }
  void* pred = msg1(pred_cls, "predicateMatchingBundleIdentifier:", ns_str(bundle_id));
  if (!pred) return 0;
  void* err = NULL;
  void* proc = ((void* (*)(void*, void*, void*, void**))objc_msgSend)(
      handle_cls, s_handle, pred, &err);
  if (!proc) return 0;
  if (msg_bool1(proc, "respondsToSelector:", sel("isValid"))) {
    return msg_bool0(proc, "isValid") ? 1 : 0;
  }
  return 1;
}

static bool try_terminate_with_fbs(const char* bundle_id) {
  load_fbs_framework();
  void* cls = cls_named("FBSSystemService");
  if (!cls || !msg_bool1(cls, "respondsToSelector:", sel("sharedService"))) return false;
  void* svc = msg0(cls, "sharedService");
  void* s = sel("terminateApplication:forReason:andReport:withDescription:");
  if (!svc || !msg_bool1(svc, "respondsToSelector:", s)) return false;
  ((void (*)(void*, void*, void*, int64_t, unsigned char, void*))objc_msgSend)(
      svc, s, ns_str(bundle_id), 1LL, 0, ns_str("ipabox-recents-removed"));
  log_msg("FBSSystemService terminateApplication(%s) dispatched", bundle_id);
  return true;
}

static bool try_terminate_with_bks(const char* bundle_id) {
  typedef void (*bks_terminate_fn)(const void* bundle_id_cf, int reason, unsigned char report,
                                   const void* desc_cf);
  static bks_terminate_fn fn = NULL;
  static int tried = 0;
  if (!tried) {
    void* h = load_bks_framework();
    if (h) fn = (bks_terminate_fn)dlsym(h, "BKSTerminateApplicationForReasonAndReportWithDescription");
    tried = 1;
  }
  if (!fn) return false;
  const void* cf_bid = CFStringCreateWithCString(NULL, bundle_id, CF_STRING_ENCODING_UTF8);
  if (!cf_bid) return false;
  const void* cf_desc =
      CFStringCreateWithCString(NULL, "ipabox-recents-removed", CF_STRING_ENCODING_UTF8);
  fn(cf_bid, 1, 0, cf_desc);
  if (cf_desc) CFRelease(cf_desc);
  CFRelease(cf_bid);
  log_msg("BKSTerminateApplication(%s) dispatched", bundle_id);
  return true;
}

static bool try_terminate_with_rbs(const char* bundle_id) {
  load_rbs_framework();
  void* pred_cls = cls_named("RBSProcessPredicate");
  void* ctx_cls = cls_named("RBSTerminateContext");
  void* req_cls = cls_named("RBSTerminateRequest");
  if (!pred_cls || !ctx_cls || !req_cls) return false;
  if (!msg_bool1(pred_cls, "respondsToSelector:", sel("predicateMatchingBundleIdentifier:"))) {
    return false;
  }
  void* pred = msg1(pred_cls, "predicateMatchingBundleIdentifier:", ns_str(bundle_id));
  if (!pred) return false;

  void* ctx = NULL;
  int ctx_owned = 0;
  if (msg_bool1(ctx_cls, "respondsToSelector:", sel("defaultContextWithExplanation:"))) {
    ctx = msg1(ctx_cls, "defaultContextWithExplanation:", ns_str("ipabox-recents-removed"));
  } else if (msg_bool1(ctx_cls, "respondsToSelector:", sel("defaultContext"))) {
    ctx = msg0(ctx_cls, "defaultContext");
  } else {
    void* alloc_ctx = msg0(ctx_cls, "alloc");
    if (alloc_ctx) {
      if (msg_bool1(alloc_ctx, "respondsToSelector:", sel("initWithExplanation:"))) {
        ctx = msg1(alloc_ctx, "initWithExplanation:", ns_str("ipabox-recents-removed"));
      } else {
        ctx = msg0(alloc_ctx, "init");
      }
      if (ctx) ctx_owned = 1;
    }
  }
  if (!ctx) return false;
  if (msg_bool1(ctx, "respondsToSelector:", sel("setReportType:"))) {
    ((void (*)(void*, void*, uint64_t))objc_msgSend)(ctx, sel("setReportType:"), 0ULL);
  }
  if (msg_bool1(ctx, "respondsToSelector:", sel("setMaximumTerminationResistance:"))) {
    ((void (*)(void*, void*, unsigned char))objc_msgSend)(
        ctx, sel("setMaximumTerminationResistance:"), 40);
  }

  void* req_alloc = msg0(req_cls, "alloc");
  void* req = (req_alloc && msg_bool1(req_alloc, "respondsToSelector:", sel("initWithPredicate:context:")))
                  ? msg2(req_alloc, "initWithPredicate:context:", pred, ctx)
                  : NULL;
  if (!req) {
    if (req_alloc) msg0(req_alloc, "release");
    if (ctx_owned) msg0(ctx, "release");
    return false;
  }
  if (!msg_bool1(req, "respondsToSelector:", sel("execute:"))) {
    msg0(req, "release");
    if (ctx_owned) msg0(ctx, "release");
    return false;
  }
  void* err = NULL;
  unsigned char ok = ((unsigned char (*)(void*, void*, void**))objc_msgSend)(
      req, sel("execute:"), &err);
  log_msg("RBSTerminateRequest(%s) -> ok=%u%s%s", bundle_id, (unsigned)ok,
          err ? " err=" : "", err ? ns_err_desc(err) : "");
  msg0(req, "release");
  if (ctx_owned) msg0(ctx, "release");
  return ok != 0;
}

static void terminate_bundle_id(const char* bundle_id) {
  if (!bundle_id || !bundle_id[0] || is_springboard_bundle(bundle_id)) return;
  if (access(kHomeReady, DARWIN_F_OK) != 0) {
    log_msg("terminate %s skipped (home not ready)", bundle_id);
    return;
  }
  void* pool = objc_autoreleasePoolPush();
  int running = rbs_process_is_running(bundle_id);
  bool fbs = try_terminate_with_fbs(bundle_id);
  if (!fbs && running != 0) {
    (void)try_terminate_with_bks(bundle_id);
  }
  if (running == 1) {
    if (fbs) {
      for (int i = 0; i < 4; ++i) {
        usleep(50000);
        if (rbs_process_is_running(bundle_id) == 0) {
          running = 0;
          break;
        }
      }
    }
    if (running == 1) {
      (void)try_terminate_with_rbs(bundle_id);
    }
  } else if (running == -1) {
    (void)try_terminate_with_rbs(bundle_id);
  }
  objc_autoreleasePoolPop(pool);
}

static void* load_mcm_framework(void) {
  static void* handle = NULL;
  static int tried = 0;
  if (!tried) {
    handle = dlopen(
        "/System/Library/PrivateFrameworks/MobileContainerManager.framework/MobileContainerManager",
        DARWIN_RTLD_NOW);
    if (!handle) {
      log_msg("dlopen MobileContainerManager failed");
    }
    tried = 1;
  }
  return handle;
}

static void wait_home_ready(int max_tenths) {
  for (int i = 0; i < max_tenths && access(kHomeReady, DARWIN_F_OK) != 0; ++i) {
    usleep(100000);
  }
}

static void write_uninstall_result(const char* status, const char* bundle_id, const char* detail) {
  write_status_file(kUninstallResultPart, kUninstallResultPath, status, bundle_id, detail);
}

static void (^const kMcmDestroyCompletion)(void*) = ^(void* error) {
  void* pool = objc_autoreleasePoolPush();
  g_mcm_ok = (error == NULL) ? 1 : 0;
  if (error) {
    const char* desc = ns_err_desc(error);
    snprintf(g_mcm_err, sizeof g_mcm_err, "%s", desc ? desc : "mcm_error");
  } else {
    g_mcm_err[0] = '\0';
  }
  objc_autoreleasePoolPop(pool);
  g_mcm_done = 1;
  void* sem = g_mcm_sem;
  if (sem) dispatch_semaphore_signal(sem);
};

static bool destroy_mcm_container(const char* cls_name, const char* bundle_id) {
  load_mcm_framework();
  void* cls = cls_named(cls_name);
  if (!cls) {
    log_msg("%s unavailable for %s", cls_name, bundle_id);
    return false;
  }
  void* err = NULL;
  unsigned char existed = 0;
  void* c = ((void* (*)(void*, void*, void*, unsigned char, unsigned char*, void**))objc_msgSend)(
      cls, sel("containerWithIdentifier:createIfNecessary:existed:error:"), ns_str(bundle_id), 0,
      &existed, &err);
  if (!c) {
    return false;
  }
  void* url = msg0(c, "url");
  void* path_ns = url ? msg0(url, "path") : NULL;
  const char* pstr = path_ns ? ns_fs_path(path_ns) : NULL;
  char path_buf[1024];
  if (pstr) {
    snprintf(path_buf, sizeof path_buf, "%s", pstr);
  } else {
    path_buf[0] = '\0';
  }

  if (msg_bool1(c, "respondsToSelector:", sel("destroyContainerWithCompletion:"))) {
    void* sem = ensure_semaphore(&g_mcm_sem);
    if (sem) {
      while (dispatch_semaphore_wait(sem, DARWIN_DISPATCH_TIME_NOW) == 0) {}
    }
    g_mcm_done = 0;
    g_mcm_ok = 0;
    g_mcm_err[0] = '\0';
    ((void (*)(void*, void*, void (^)(void*)))objc_msgSend)(
        c, sel("destroyContainerWithCompletion:"), kMcmDestroyCompletion);
    if (sem) {
      dispatch_semaphore_wait(sem, dispatch_time(DARWIN_DISPATCH_TIME_NOW, 5000000000LL));
    } else {
      for (int i = 0; i < 100 && !g_mcm_done; ++i) usleep(50000);
    }
    log_msg("%s(%s) destroy -> done=%d ok=%d%s%s", cls_name, bundle_id, g_mcm_done, g_mcm_ok,
            g_mcm_err[0] ? " err=" : "", g_mcm_err[0] ? g_mcm_err : "");
  }

  if (url && path_buf[0] && access(path_buf, DARWIN_F_OK) == 0) {
    void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
    void* rm_err = NULL;
    unsigned char rm_ok = ((unsigned char (*)(void*, void*, void*, void**))objc_msgSend)(
        fm, sel("removeItemAtURL:error:"), url, &rm_err);
    if (!rm_ok && rm_err) {
      log_msg("%s(%s) fallback remove failed: %s", cls_name, bundle_id, ns_err_desc(rm_err));
    }
  }
  return true;
}

static bool rebuild_launch_services(const char* reason, unsigned char include_system,
                                    unsigned char include_user) {
  void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
  if (!ws) {
    log_msg("LSApplicationWorkspace unavailable (%s)", reason ? reason : "");
    return false;
  }
  __sync_add_and_fetch(&g_ls_rebuilding, 1);
  int64_t t0 = monotonic_ms();
  unsigned char ok = ((unsigned char (*)(void*, void*, unsigned char, unsigned char, unsigned char))
                          objc_msgSend)(
      ws, sel("_LSPrivateRebuildApplicationDatabasesForSystemApps:internal:user:"), include_system,
      0, include_user);
  log_msg("rebuilt LaunchServices (%s, system=%u, user=%u) -> ok=%u in %ld ms", reason ? reason : "",
          (unsigned)include_system, (unsigned)include_user, (unsigned)ok,
          (long)(monotonic_ms() - t0));
  __sync_sub_and_fetch(&g_ls_rebuilding, 1);
  return ok != 0;
}

static void uninstall_bundle_id(const char* bundle_id) {
  void* pool = objc_autoreleasePoolPush();
  wait_home_ready(300);
  (void)destroy_mcm_container("MCMAppContainer", bundle_id);
  (void)destroy_mcm_container("MCMAppDataContainer", bundle_id);
  wait_for_launch_idle(10000);

  void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
  bool still_installed = false;
  if (!is_apple_bundle_id(bundle_id)) {
    bool ok = rebuild_launch_services(bundle_id, 0, 1);
    still_installed = ws && msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id));
    if (!ok || still_installed) {
      (void)rebuild_launch_services(bundle_id, 1, 1);
      still_installed = ws && msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id));
    }
  } else {
    (void)rebuild_launch_services(bundle_id, 1, 1);
    still_installed = ws && msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id));
  }
  if (still_installed) {
    (void)rebuild_launch_services(bundle_id, 1, 0);
    still_installed = ws && msg_bool1(ws, "applicationIsInstalled:", ns_str(bundle_id));
  }
  log_msg("uninstall %s: still_installed=%d", bundle_id, still_installed ? 1 : 0);
  write_uninstall_result(still_installed ? "FAIL" : "OK", bundle_id,
                         still_installed ? "still_registered" : "ok");
  objc_autoreleasePoolPop(pool);
}

static void* uninstall_queue(void) {
  if (!g_uninstall_queue) {
    void* q = dispatch_queue_create("dev.ipabox.uninstall", NULL);
    if (q && !__sync_bool_compare_and_swap(&g_uninstall_queue, NULL, q)) {
      // Another thread initialized g_uninstall_queue first.
    }
  }
  return g_uninstall_queue;
}

static void uninstall_req_work(void* ctx) {
  struct uninstall_req* req = (struct uninstall_req*)ctx;
  if (!req) return;
  int is_rebuild = req->is_rebuild;
  char bid[256];
  snprintf(bid, sizeof bid, "%s", req->bid);
  free(req);
  if (!bid[0]) return;
  if (is_rebuild) {
    void* pool = objc_autoreleasePoolPush();
    wait_home_ready(300);
    wait_for_launch_idle(15000);
    bool ok = false;
    if (strcmp(bid, "full") == 0) {
      ok = rebuild_launch_services(bid, 1, 1);
    } else {
      ok = rebuild_launch_services(bid, 0, 1);
      if (!ok) ok = rebuild_launch_services(bid, 1, 1);
    }
    log_msg("rebuild_ls(%s) -> %d", bid, ok ? 1 : 0);
    write_uninstall_result(ok ? "OK" : "FAIL", bid, ok ? "rebuilt" : "rebuild_failed");
    objc_autoreleasePoolPop(pool);
  } else {
    uninstall_bundle_id(bid);
  }
}

static void pending_uninstalls_work(void* ctx) {
  (void)ctx;
  if (access(kPendingUninstallsPath, DARWIN_F_OK) != 0 &&
      access(kPendingUninstallsWork, DARWIN_F_OK) != 0) {
    return;
  }
  wait_home_ready(600);
  void* pool = objc_autoreleasePoolPush();
  static char verify_bids[32][256];
  for (int pass = 0; pass < 3; ++pass) {
    if (access(kPendingUninstallsWork, DARWIN_F_OK) != 0) {
      if (access(kPendingUninstallsPath, DARWIN_F_OK) != 0) break;
      if (rename(kPendingUninstallsPath, kPendingUninstallsWork) != 0) break;
    }
    int fd = open(kPendingUninstallsWork, DARWIN_O_RDONLY | DARWIN_O_CLOEXEC);
    char buf[8192];
    size_t used = 0;
    if (fd >= 0) {
      while (used + 1 < sizeof buf) {
        long nr = read(fd, buf + used, sizeof buf - 1 - used);
        if (nr <= 0) break;
        used += (size_t)nr;
      }
      close(fd);
    }
    buf[used] = '\0';
    unlink(kPendingUninstallsWork);

    bool need_rebuild = false;
    bool need_system = false;
    int verify_count = 0;
    size_t pos = 0;
    while (pos < used) {
      while (pos < used &&
             (buf[pos] == '\n' || buf[pos] == '\r' || buf[pos] == ' ' || buf[pos] == '\t')) {
        ++pos;
      }
      if (pos >= used) break;
      size_t start = pos;
      while (pos < used && buf[pos] != '\n' && buf[pos] != '\r') {
        ++pos;
      }
      size_t end = pos;
      while (end > start && (buf[end - 1] == ' ' || buf[end - 1] == '\t')) {
        --end;
      }
      if (end > start) {
        char line[256];
        size_t len = end - start;
        if (len >= sizeof line) len = sizeof line - 1;
        memcpy(line, buf + start, len);
        line[len] = '\0';
        need_rebuild = true;
        if (strcmp(line, "__REBUILD__") != 0) {
          if (is_apple_bundle_id(line)) need_system = true;
          if (verify_count < 32) {
            snprintf(verify_bids[verify_count++], sizeof verify_bids[0], "%s", line);
          }
          (void)destroy_mcm_container("MCMAppContainer", line);
          (void)destroy_mcm_container("MCMAppDataContainer", line);
          log_msg("processed queued offline uninstall: %s", line);
        } else {
          log_msg("processed queued LaunchServices rebuild");
        }
      }
    }
    if (need_rebuild) {
      wait_boot_launch_grace_window();
      if (need_system) {
        (void)rebuild_launch_services("pending_uninstalls", 1, 1);
      } else {
        bool ok = rebuild_launch_services("pending_uninstalls", 0, 1);
        bool need_fallback = !ok;
        if (!need_fallback && verify_count > 0) {
          void* ws = msg0(cls_named("LSApplicationWorkspace"), "defaultWorkspace");
          for (int i = 0; i < verify_count; ++i) {
            if (ws && msg_bool1(ws, "applicationIsInstalled:", ns_str(verify_bids[i]))) {
              log_msg("user-only rebuild left %s registered; running full rebuild", verify_bids[i]);
              need_fallback = true;
              break;
            }
          }
        }
        if (need_fallback) {
          (void)rebuild_launch_services("pending_uninstalls_full", 1, 1);
        }
      }
    }
  }
  objc_autoreleasePoolPop(pool);
}

static void schedule_pending_uninstalls(void) {
  void* q = uninstall_queue();
  if (q) dispatch_async_f(q, NULL, pending_uninstalls_work);
}

static bool parse_control_text(const char* raw, char* verb_out, size_t verb_cap,
                               char* bid_out, size_t bid_cap) {
  verb_out[0] = '\0';
  bid_out[0] = '\0';
  if (!raw) return false;
  const char* p = raw;
  while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') ++p;
  if (!*p) return false;

  size_t vi = 0;
  while (*p && *p != ' ' && *p != '\t' && *p != '\r' && *p != '\n') {
    if (vi + 1 < verb_cap) verb_out[vi++] = *p;
    ++p;
  }
  verb_out[vi] = '\0';

  while (*p == ' ' || *p == '\t') ++p;
  size_t bi = 0;
  while (*p && *p != ' ' && *p != '\t' && *p != '\r' && *p != '\n') {
    if (bi + 1 < bid_cap) bid_out[bi++] = *p;
    ++p;
  }
  bid_out[bi] = '\0';
  return verb_out[0] != '\0' && bid_out[0] != '\0';
}

static bool has_suffix_ci(const char* name, const char* suffix) {
  if (!name || !suffix) return false;
  size_t nlen = strlen(name);
  size_t slen = strlen(suffix);
  if (nlen < slen) return false;
  const char* a = name + (nlen - slen);
  for (size_t i = 0; i < slen; ++i) {
    char ca = a[i];
    char cb = suffix[i];
    if (ca >= 'A' && ca <= 'Z') ca = (char)(ca + ('a' - 'A'));
    if (cb >= 'A' && cb <= 'Z') cb = (char)(cb + ('a' - 'A'));
    if (ca != cb) return false;
  }
  return true;
}

static bool is_video_filename(const char* name) {
  static const char* const kVideoExts[] = {".mp4", ".mov", ".m4v", ".3gp", ".mkv", ".avi", ".webm"};
  for (size_t i = 0; i < sizeof kVideoExts / sizeof kVideoExts[0]; ++i) {
    if (has_suffix_ci(name, kVideoExts[i])) return true;
  }
  return false;
}

static void* load_photos_framework(void) {
  static void* handle = NULL;
  static int tried = 0;
  if (!tried) {
    handle = dlopen("/System/Library/Frameworks/Photos.framework/Photos", DARWIN_RTLD_NOW);
    tried = 1;
  }
  return handle;
}

static void write_photo_result(const char* status, int ok_count, int fail_count, const char* detail) {
  char line[512];
  int n = snprintf(line, sizeof line, "%s %d %d %s\n", status, ok_count, fail_count,
                   detail && detail[0] ? detail : "ok");
  if (n <= 0) return;
  if (n > (int)(sizeof line - 1)) n = (int)(sizeof line - 1);
  int fd = open(kPhotoResultPart, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_TRUNC | DARWIN_O_CLOEXEC,
                0644);
  if (fd >= 0) {
    (void)write(fd, line, (size_t)n);
    close(fd);
    rename(kPhotoResultPart, kPhotoResultPath);
  }
}

static void (^const kPhotoChangeBlock)(void) = ^(void) {
  void* req_cls = cls_named("PHAssetChangeRequest");
  if (!req_cls || !g_photo_pending_url) return;
  if (g_photo_pending_is_video) {
    msg1(req_cls, "creationRequestForAssetFromVideoAtFileURL:", g_photo_pending_url);
  } else {
    msg1(req_cls, "creationRequestForAssetFromImageAtFileURL:", g_photo_pending_url);
  }
};

static bool import_single_photo_file(void* lib, const char* cpath, const char* name,
                                     char* err_out, size_t err_cap) {
  void* url_cls = cls_named("NSURL");
  void* path_ns = ns_str(cpath);
  void* url = url_cls && path_ns ? msg1(url_cls, "fileURLWithPath:", path_ns) : NULL;
  if (!url) {
    snprintf(err_out, err_cap, "invalid_file_url");
    return false;
  }
  for (int attempt = 0; attempt < 2; ++attempt) {
    if (attempt > 0) usleep(1500000);
    g_photo_pending_url = url;
    g_photo_pending_is_video = is_video_filename(name) ? 1 : 0;
    void* err = NULL;
    unsigned char ok = ((unsigned char (*)(void*, void*, void (^)(void), void**))objc_msgSend)(
        lib, sel("performChangesAndWait:error:"), kPhotoChangeBlock, &err);
    g_photo_pending_url = NULL;
    if (ok != 0) return true;
    const char* desc = err ? ns_err_desc(err) : "performChanges_failed";
    snprintf(err_out, err_cap, "%s", desc ? desc : "performChanges_failed");
  }
  return false;
}

static void photo_inbox_work(void* ctx) {
  (void)ctx;
  void* pool = objc_autoreleasePoolPush();
  void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
  void* names = fm ? msg2(fm, "contentsOfDirectoryAtPath:error:", ns_str(kPhotoInboxPath), NULL) : NULL;
  void* sorted = names ? msg1(names, "sortedArrayUsingSelector:", sel("compare:")) : NULL;
  uintptr_t count = sorted ? msg_uint0(sorted, "count") : 0;

  uintptr_t queued = 0;
  for (uintptr_t i = 0; i < count; ++i) {
    void* name_ns = msg_at(sorted, i);
    const char* name = ns_utf8(name_ns);
    if (name && name[0] != '.' && !msg_bool1(name_ns, "hasSuffix:", ns_str(".part"))) {
      queued++;
    }
  }
  if (queued == 0) {
    objc_autoreleasePoolPop(pool);
    return;
  }

  for (int i = 0; i < 600 && access(kHomeReady, DARWIN_F_OK) != 0; ++i) {
    usleep(100000);
  }

  load_photos_framework();
  void* lib_cls = cls_named("PHPhotoLibrary");
  void* lib = lib_cls ? msg0(lib_cls, "sharedPhotoLibrary") : NULL;
  if (!lib) {
    log_msg("PHPhotoLibrary unavailable (%lu files pending)", (unsigned long)queued);
    write_photo_result("FAIL", 0, (int)queued, "photos_framework_unavailable");
    objc_autoreleasePoolPop(pool);
    return;
  }

  int ok_count = 0;
  int fail_count = 0;
  char last_err[256];
  last_err[0] = '\0';

  for (uintptr_t i = 0; i < count; ++i) {
    void* item_pool = objc_autoreleasePoolPush();
    void* name_ns = msg_at(sorted, i);
    const char* name = ns_utf8(name_ns);
    if (name && name[0] != '.' && !msg_bool1(name_ns, "hasSuffix:", ns_str(".part"))) {
      void* full_ns = msg1(ns_str(kPhotoInboxPath), "stringByAppendingPathComponent:", name_ns);
      const char* cpath = ns_fs_path(full_ns);
      if (cpath) {
        char err_buf[256];
        err_buf[0] = '\0';
        if (import_single_photo_file(lib, cpath, name, err_buf, sizeof err_buf)) {
          ok_count++;
          log_msg("imported into iOS Photos: %s", name);
        } else {
          fail_count++;
          snprintf(last_err, sizeof last_err, "%s", err_buf[0] ? err_buf : "import_failed");
          log_msg("failed to import %s into iOS Photos: %s", name, last_err);
        }
        unlink(cpath);
      }
    }
    objc_autoreleasePoolPop(item_pool);
  }

  write_photo_result(fail_count == 0 ? "OK" : "FAIL", ok_count, fail_count,
                     fail_count == 0 ? "ok" : last_err);
  objc_autoreleasePoolPop(pool);
}

static void schedule_photo_inbox_scan(void) {
  if (!g_photo_queue) {
    void* q = dispatch_queue_create("dev.ipabox.photo-import", NULL);
    if (q && !__sync_bool_compare_and_swap(&g_photo_queue, NULL, q)) {
      // Another thread initialized g_photo_queue first.
    }
  }
  if (g_photo_queue) dispatch_async_f(g_photo_queue, NULL, photo_inbox_work);
}

// --- MediaRemote NowPlaying & remote command bridge ---

#define MEDIA_MAX_ARTWORK_BYTES (2u * 1024u * 1024u)

struct media_cmd_req {
  char arg[128];
};

static int64_t wall_clock_ms(void) {
  struct darwin_timespec ts;
  ts.tv_sec = 0;
  ts.tv_nsec = 0;
  if (clock_gettime(DARWIN_CLOCK_REALTIME, &ts) != 0) return 0;
  return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000L);
}

static uint64_t parse_u64_str(const char* s) {
  uint64_t v = 0;
  if (!s) return 0;
  while (*s == ' ' || *s == '\t') ++s;
  while (*s >= '0' && *s <= '9') {
    v = v * 10u + (uint64_t)(*s - '0');
    ++s;
  }
  return v;
}

static uint64_t fnv1a_64(const uint8_t* data, size_t len) {
  uint64_t h = 14695981039346656037ULL;
  for (size_t i = 0; i < len; ++i) {
    h ^= (uint64_t)data[i];
    h *= 1099511628211ULL;
  }
  return h;
}

static void json_append_raw(char* dst, size_t cap, size_t* pos, const char* s) {
  if (!dst || !pos || !s || *pos + 1 >= cap) return;
  while (*s && *pos + 1 < cap) {
    dst[(*pos)++] = *s++;
  }
  dst[*pos] = '\0';
}

static void json_append_str(char* dst, size_t cap, size_t* pos, const char* s) {
  if (!dst || !pos || *pos + 2 >= cap) return;
  dst[(*pos)++] = '"';
  if (s) {
    const unsigned char* p = (const unsigned char*)s;
    while (*p && *pos + 7 < cap) {
      unsigned char c = *p++;
      if (c == '"' || c == '\\') {
        dst[(*pos)++] = '\\';
        dst[(*pos)++] = (char)c;
      } else if (c == '\n') {
        dst[(*pos)++] = '\\';
        dst[(*pos)++] = 'n';
      } else if (c == '\r') {
        dst[(*pos)++] = '\\';
        dst[(*pos)++] = 'r';
      } else if (c == '\t') {
        dst[(*pos)++] = '\\';
        dst[(*pos)++] = 't';
      } else if (c < 0x20) {
        int n = snprintf(dst + *pos, cap - *pos, "\\u%04x", (unsigned)c);
        if (n > 0 && *pos + (size_t)n < cap) *pos += (size_t)n;
      } else {
        dst[(*pos)++] = (char)c;
      }
    }
  }
  if (*pos + 1 < cap) dst[(*pos)++] = '"';
  dst[*pos] = '\0';
}

static void* media_queue(void) {
  if (!g_media_queue) {
    void* q = dispatch_queue_create("dev.ipabox.media-remote", NULL);
    if (q && !__sync_bool_compare_and_swap(&g_media_queue, NULL, q)) {
      // Another thread initialized g_media_queue first.
    }
  }
  return g_media_queue;
}

static void* load_mediaremote(void) {
  static int tried = 0;
  if (!tried) {
    tried = 1;
    g_mr_handle = dlopen("/System/Library/PrivateFrameworks/MediaRemote.framework/MediaRemote",
                         DARWIN_RTLD_NOW);
    if (g_mr_handle) {
      g_mr_register_notifs = (void (*)(void*))dlsym(
          g_mr_handle, "MRMediaRemoteRegisterForNowPlayingNotifications");
      g_mr_get_info = (void (*)(void*, void (^)(void*)))dlsym(
          g_mr_handle, "MRMediaRemoteGetNowPlayingInfo");
      g_mr_get_playing = (void (*)(void*, void (^)(unsigned char)))dlsym(
          g_mr_handle, "MRMediaRemoteGetNowPlayingApplicationIsPlaying");
      g_mr_send_command = (unsigned char (*)(uint32_t, void*))dlsym(
          g_mr_handle, "MRMediaRemoteSendCommand");
      g_mr_set_elapsed = (void (*)(double))dlsym(
          g_mr_handle, "MRMediaRemoteSetElapsedTime");
    }
  }
  return g_mr_handle;
}

static void* mr_const_key(const char* sym_name, const char* fallback) {
  if (g_mr_handle && sym_name) {
    void** sym = (void**)dlsym(g_mr_handle, sym_name);
    if (sym && *sym) return *sym;
  }
  return ns_str(fallback);
}

static void write_file_atomic(const char* part_path, const char* final_path,
                              const void* data, size_t len) {
  int fd = open(part_path, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_TRUNC | DARWIN_O_CLOEXEC,
                0644);
  if (fd < 0) return;
  const uint8_t* p = (const uint8_t*)data;
  size_t left = len;
  bool ok = true;
  while (left > 0) {
    long nw = write(fd, p, left);
    if (nw <= 0) {
      if (nw < 0 && *__error() == DARWIN_EINTR) continue;
      ok = false;
      break;
    }
    p += (size_t)nw;
    left -= (size_t)nw;
  }
  if (close(fd) != 0) ok = false;
  if (ok) {
    rename(part_path, final_path);
  } else {
    unlink(part_path);
  }
}

static void write_now_playing_inactive(void) {
  if (g_media_art_hash != 0) {
    unlink(kNowPlayingArtPath);
    g_media_art_hash = 0;
  }
  static const char kInactive[] = "{\"active\":false}\n";
  write_file_atomic(kNowPlayingPart, kNowPlayingPath, kInactive, sizeof(kInactive) - 1);
  if (g_media_last_log_sig[0] != '\0') {
    g_media_last_log_sig[0] = '\0';
    log_msg("media now-playing cleared");
  }
}

static const char* dict_str_val(void* dict, const char* sym_name, const char* fallback_key) {
  if (!dict) return NULL;
  void* key = mr_const_key(sym_name, fallback_key);
  if (!key) return NULL;
  void* val = msg1(dict, "objectForKey:", key);
  if (!val) return NULL;
  void* str_cls = objc_getClass("NSString");
  if (str_cls && !objc_opt_isKindOfClass(val, str_cls)) return NULL;
  return ns_utf8(val);
}

static bool dict_double_val(void* dict, const char* sym_name, const char* fallback_key,
                            double* out) {
  if (!dict || !out) return false;
  void* key = mr_const_key(sym_name, fallback_key);
  if (!key) return false;
  void* val = msg1(dict, "objectForKey:", key);
  if (!val) return false;
  if (!msg_bool1(val, "respondsToSelector:", sel("doubleValue"))) return false;
  *out = ((double (*)(void*, void*))objc_msgSend)(val, sel("doubleValue"));
  return true;
}

static bool dict_timestamp_ms(void* dict, int64_t* out_ms) {
  if (!dict || !out_ms) return false;
  void* key = mr_const_key("kMRMediaRemoteNowPlayingInfoTimestamp",
                           "kMRMediaRemoteNowPlayingInfoTimestamp");
  if (!key) return false;
  void* val = msg1(dict, "objectForKey:", key);
  if (!val) return false;
  if (!msg_bool1(val, "respondsToSelector:", sel("timeIntervalSince1970"))) return false;
  double sec = ((double (*)(void*, void*))objc_msgSend)(val, sel("timeIntervalSince1970"));
  if (sec <= 1000000000.0 || sec >= 4000000000.0) return false;
  *out_ms = (int64_t)(sec * 1000.0);
  return true;
}

static void (^const kMediaInfoBlock)(void*) = ^(void* info) {
  __sync_fetch_and_add(&g_media_info_cb_count, 1);
  void* pool = objc_autoreleasePoolPush();
  if (!info || !msg_bool1(info, "respondsToSelector:", sel("objectForKey:"))) {
    if (!g_media_empty_logged) {
      g_media_empty_logged = 1;
      log_msg("media info empty: info=%d keys=0 playing=%d", info != NULL, g_media_playing);
    }
    g_media_has_track = 0;
    write_now_playing_inactive();
    g_media_refresh_pending = 0;
    objc_autoreleasePoolPop(pool);
    return;
  }

  const char* title = dict_str_val(info, "kMRMediaRemoteNowPlayingInfoTitle",
                                   "kMRMediaRemoteNowPlayingInfoTitle");
  if (!title || !title[0]) {
    title = dict_str_val(info, "kMRMediaRemoteNowPlayingInfoDisplayName",
                         "kMRMediaRemoteNowPlayingInfoDisplayName");
  }
  if (!title || !title[0]) {
    if (!g_media_empty_logged) {
      g_media_empty_logged = 1;
      uintptr_t kc = msg_bool1(info, "respondsToSelector:", sel("count"))
                         ? msg_uint0(info, "count") : 0;
      char key_sample[384];
      key_sample[0] = '\0';
      if (kc > 0 && msg_bool1(info, "respondsToSelector:", sel("allKeys"))) {
        void* keys = msg0(info, "allKeys");
        uintptr_t nkeys = keys ? msg_uint0(keys, "count") : 0;
        if (nkeys > 6) nkeys = 6;
        size_t kp = 0;
        for (uintptr_t i = 0; i < nkeys && kp + 2 < sizeof key_sample; ++i) {
          void* kobj = msg_at(keys, i);
          const char* ks = kobj ? ns_utf8(kobj) : NULL;
          if (!ks || !ks[0]) continue;
          if (kp > 0) key_sample[kp++] = ',';
          int w = snprintf(key_sample + kp, sizeof key_sample - kp, "%s", ks);
          if (w > 0) {
            if (kp + (size_t)w >= sizeof key_sample) {
              kp = sizeof key_sample - 1;
              break;
            }
            kp += (size_t)w;
          }
        }
        key_sample[kp] = '\0';
      }
      if (key_sample[0]) {
        log_msg("media info empty: info=1 keys=%lu playing=%d sample=[%s]",
                (unsigned long)kc, g_media_playing, key_sample);
      } else {
        log_msg("media info empty: info=1 keys=%lu playing=%d", (unsigned long)kc, g_media_playing);
      }
    }
    g_media_has_track = 0;
    write_now_playing_inactive();
    g_media_refresh_pending = 0;
    objc_autoreleasePoolPop(pool);
    return;
  }
  g_media_empty_logged = 0;
  g_media_has_track = 1;
  const char* artist = dict_str_val(info, "kMRMediaRemoteNowPlayingInfoArtist",
                                    "kMRMediaRemoteNowPlayingInfoArtist");
  const char* album = dict_str_val(info, "kMRMediaRemoteNowPlayingInfoAlbum",
                                   "kMRMediaRemoteNowPlayingInfoAlbum");
  double duration_sec = 0.0;
  double elapsed_sec = 0.0;
  double rate = 0.0;
  bool has_dur = dict_double_val(info, "kMRMediaRemoteNowPlayingInfoDuration",
                                 "kMRMediaRemoteNowPlayingInfoDuration", &duration_sec);
  bool has_elapsed = dict_double_val(info, "kMRMediaRemoteNowPlayingInfoElapsedTime",
                                     "kMRMediaRemoteNowPlayingInfoElapsedTime", &elapsed_sec);
  bool has_rate = dict_double_val(info, "kMRMediaRemoteNowPlayingInfoPlaybackRate",
                                  "kMRMediaRemoteNowPlayingInfoPlaybackRate", &rate);
  if (duration_sec < 0.0 || !has_dur) duration_sec = 0.0;
  if (elapsed_sec < 0.0 || !has_elapsed) elapsed_sec = 0.0;
  int playing = 0;
  if (g_media_has_is_playing) {
    playing = g_media_playing ? 1 : 0;
    if (playing && has_rate && rate <= 0.01) {
      playing = 0;
    }
  } else if (has_rate) {
    playing = rate > 0.01 ? 1 : 0;
  } else {
    playing = 1;
  }
  if (!has_rate) rate = playing ? 1.0 : 0.0;
  if (rate < 0.0) rate = 0.0;

  int64_t now_ms = wall_clock_ms();
  int64_t updated_ms = now_ms;
  int64_t ts_ms = 0;
  if (dict_timestamp_ms(info, &ts_ms)) {
    int64_t diff = now_ms - ts_ms;
    if (diff < 0) diff = -diff;
    if (diff <= 3600000LL) updated_ms = ts_ms;
  }

  char art_hash_hex[24];
  art_hash_hex[0] = '\0';
  void* art_key = mr_const_key("kMRMediaRemoteNowPlayingInfoArtworkData",
                               "kMRMediaRemoteNowPlayingInfoArtworkData");
  void* art_obj = art_key ? msg1(info, "objectForKey:", art_key) : NULL;
  if (art_obj && msg_bool1(art_obj, "respondsToSelector:", sel("bytes")) &&
      msg_bool1(art_obj, "respondsToSelector:", sel("length"))) {
    uintptr_t art_len = msg_uint0(art_obj, "length");
    const uint8_t* art_bytes = (const uint8_t*)msg0(art_obj, "bytes");
    if (art_bytes && art_len > 0 && art_len <= MEDIA_MAX_ARTWORK_BYTES) {
      uint64_t h = fnv1a_64(art_bytes, (size_t)art_len);
      if (h == 0) h = 1;
      if (h != g_media_art_hash) {
        write_file_atomic(kNowPlayingArtPart, kNowPlayingArtPath, art_bytes, (size_t)art_len);
        g_media_art_hash = h;
      }
      snprintf(art_hash_hex, sizeof art_hash_hex, "%016llx", (unsigned long long)h);
    } else if (g_media_art_hash != 0) {
      unlink(kNowPlayingArtPath);
      g_media_art_hash = 0;
    }
  } else if (g_media_art_hash != 0) {
    unlink(kNowPlayingArtPath);
    g_media_art_hash = 0;
  }

  long long dur_ms = (long long)(duration_sec * 1000.0);
  long long elap_ms = (long long)(elapsed_sec * 1000.0);
  char json[4096];
  size_t pos = 0;
  json[0] = '\0';
  json_append_raw(json, sizeof json, &pos, "{\"active\":true,\"playing\":");
  json_append_raw(json, sizeof json, &pos, playing ? "true" : "false");
  json_append_raw(json, sizeof json, &pos, ",\"title\":");
  json_append_str(json, sizeof json, &pos, title);
  json_append_raw(json, sizeof json, &pos, ",\"artist\":");
  json_append_str(json, sizeof json, &pos, artist ? artist : "");
  json_append_raw(json, sizeof json, &pos, ",\"album\":");
  json_append_str(json, sizeof json, &pos, album ? album : "");
  json_append_raw(json, sizeof json, &pos, ",\"app\":");
  json_append_str(json, sizeof json, &pos, "");
  json_append_raw(json, sizeof json, &pos, ",\"bundle\":");
  json_append_str(json, sizeof json, &pos, g_last_fg_bundle);
  char numbuf[192];
  int nn = snprintf(numbuf, sizeof numbuf,
                    ",\"durationMs\":%lld,\"elapsedMs\":%lld,\"rate\":%.3f,\"updatedMs\":%lld,\"artHash\":",
                    dur_ms, elap_ms, rate, (long long)updated_ms);
  if (nn > 0) json_append_raw(json, sizeof json, &pos, numbuf);
  json_append_str(json, sizeof json, &pos, art_hash_hex);
  json_append_raw(json, sizeof json, &pos, "}\n");
  write_file_atomic(kNowPlayingPart, kNowPlayingPath, json, pos);

  char sig[320];
  snprintf(sig, sizeof sig, "%d|%s|%s|%s", playing, g_last_fg_bundle, title, artist ? artist : "");
  if (strcmp(sig, g_media_last_log_sig) != 0) {
    snprintf(g_media_last_log_sig, sizeof g_media_last_log_sig, "%s", sig);
    log_msg("media now-playing: playing=%d app=%s title=%s artist=%s dur=%lldms",
            playing, g_last_fg_bundle[0] ? g_last_fg_bundle : "?", title, artist ? artist : "", dur_ms);
  }
  g_media_refresh_pending = 0;
  objc_autoreleasePoolPop(pool);
};

static void request_media_info_step(void) {
  void* q = media_queue();
  if (g_mr_get_info && q) {
    g_mr_get_info(q, kMediaInfoBlock);
  } else {
    g_media_refresh_pending = 0;
  }
}

static void schedule_media_refresh(void);

static void (^const kMediaPlayingBlock)(unsigned char) = ^(unsigned char is_playing) {
  __sync_fetch_and_add(&g_media_playing_cb_count, 1);
  int prev = g_media_playing;
  g_media_playing = is_playing ? 1 : 0;
  g_media_has_is_playing = 1;
  if (!g_media_playing_cb_logged) {
    g_media_playing_cb_logged = 1;
    log_msg("media playing cb: is_playing=%d", g_media_playing);
  }
  if (prev != g_media_playing && !g_media_refresh_pending) {
    schedule_media_refresh();
  }
};

static void media_refresh_work(void* ctx) {
  (void)ctx;
  if (!g_mr_get_info) {
    g_media_refresh_pending = 0;
    return;
  }
  int calls = __sync_add_and_fetch(&g_media_refresh_calls, 1);
  if (calls >= 3 && g_media_info_cb_count == 0 && !g_media_cb_warn_logged) {
    g_media_cb_warn_logged = 1;
    log_msg("media warn: info callback not invoked after %d refreshes (playing_cb=%d)",
            calls, g_media_playing_cb_count);
  }
  void* q = media_queue();
  if (g_mr_get_playing && q) {
    g_mr_get_playing(q, kMediaPlayingBlock);
  }
  request_media_info_step();
}

static void schedule_media_refresh(void) {
  if (!g_mr_get_info) return;
  int64_t now = monotonic_ms();
  if (g_media_refresh_pending) {
    if (now - g_media_refresh_started_ms < 2000LL) return;
  }
  g_media_refresh_pending = 1;
  g_media_refresh_started_ms = now;
  void* q = media_queue();
  if (q) dispatch_async_f(q, NULL, media_refresh_work);
}

static void media_followup_refresh_work(void* ctx) {
  (void)ctx;
  usleep(250000);
  schedule_media_refresh();
  usleep(600000);
  schedule_media_refresh();
}

static void (^const kMediaNotifBlock)(void*) = ^(void* note) {
  (void)note;
  schedule_media_refresh();
};

static void media_init_work(void* ctx) {
  (void)ctx;
  void* pool = objc_autoreleasePoolPush();
  for (int i = 0; i < 1200 && access(kHomeReady, DARWIN_F_OK) != 0; ++i) {
    usleep(100000);
  }
  if (!load_mediaremote()) {
    log_msg("MediaRemote.framework unavailable");
    objc_autoreleasePoolPop(pool);
    return;
  }
  log_msg("MediaRemote loaded: reg=%d info=%d playing=%d cmd=%d seek=%d",
          g_mr_register_notifs != NULL, g_mr_get_info != NULL, g_mr_get_playing != NULL,
          g_mr_send_command != NULL, g_mr_set_elapsed != NULL);

  void* nc = msg0(cls_named("NSNotificationCenter"), "defaultCenter");
  if (nc && msg_bool1(nc, "respondsToSelector:",
                      sel("addObserverForName:object:queue:usingBlock:"))) {
    static const char* const kNotifs[] = {
        "kMRMediaRemoteNowPlayingInfoDidChangeNotification",
        "kMRMediaRemoteNowPlayingApplicationIsPlayingDidChangeNotification",
        "kMRMediaRemoteNowPlayingApplicationDidChangeNotification",
        "kMRMediaRemoteNowPlayingPlaybackQueueChangedNotification",
    };
    for (size_t i = 0; i < sizeof(kNotifs) / sizeof(kNotifs[0]); ++i) {
      void* name = mr_const_key(kNotifs[i], kNotifs[i]);
      if (name) {
        ((void* (*)(void*, void*, void*, void*, void*, void (^)(void*)))objc_msgSend)(
            nc, sel("addObserverForName:object:queue:usingBlock:"), name, NULL, NULL,
            kMediaNotifBlock);
      }
    }
  }
  void* q = media_queue();
  if (g_mr_register_notifs && q) {
    g_mr_register_notifs(q);
  }
  g_media_initialized = 1;
  schedule_media_refresh();
  objc_autoreleasePoolPop(pool);
  for (;;) {
    usleep((g_media_has_track || g_media_playing) ? 2000000u : 4000000u);
    schedule_media_refresh();
  }
}

static void schedule_media_init(void) {
  void* q = dispatch_get_global_queue(DARWIN_QOS_CLASS_USER_INITIATED, 0);
  if (q) dispatch_async_f(q, NULL, media_init_work);
}

static void media_cmd_work(void* ctx) {
  struct media_cmd_req* req = (struct media_cmd_req*)ctx;
  if (!req) return;
  void* pool = objc_autoreleasePoolPush();
  if (!g_media_initialized) load_mediaremote();
  const char* arg = req->arg;
  int rc = 0;
  if (strcmp(arg, "refresh") == 0) {
    schedule_media_refresh();
    free(req);
    objc_autoreleasePoolPop(pool);
    return;
  } else if (strcmp(arg, "play") == 0) {
    if (g_mr_send_command) rc = g_mr_send_command(0, NULL) ? 1 : 0;
  } else if (strcmp(arg, "pause") == 0) {
    if (g_mr_send_command) rc = g_mr_send_command(1, NULL) ? 1 : 0;
  } else if (strcmp(arg, "toggle") == 0) {
    if (g_mr_send_command) rc = g_mr_send_command(2, NULL) ? 1 : 0;
  } else if (strcmp(arg, "stop") == 0) {
    if (g_mr_send_command) rc = g_mr_send_command(3, NULL) ? 1 : 0;
  } else if (strcmp(arg, "next") == 0) {
    if (g_mr_send_command) rc = g_mr_send_command(4, NULL) ? 1 : 0;
  } else if (strcmp(arg, "prev") == 0) {
    if (g_mr_send_command) rc = g_mr_send_command(5, NULL) ? 1 : 0;
  } else if (strncmp(arg, "seek:", 5) == 0) {
    uint64_t ms = parse_u64_str(arg + 5);
    double sec = (double)ms / 1000.0;
    if (g_mr_set_elapsed) {
      g_mr_set_elapsed(sec);
      rc = 1;
    } else if (g_mr_send_command) {
      void* num_cls = cls_named("NSNumber");
      void* dict_cls = cls_named("NSDictionary");
      void* key = mr_const_key("kMRMediaRemoteOptionPlaybackPosition",
                               "kMRMediaRemoteOptionPlaybackPosition");
      void* num = num_cls ? ((void* (*)(void*, void*, double))objc_msgSend)(
                                num_cls, sel("numberWithDouble:"), sec)
                          : NULL;
      void* dict = (dict_cls && key && num)
                       ? msg2(dict_cls, "dictionaryWithObject:forKey:", num, key)
                       : NULL;
      rc = g_mr_send_command(24, dict) ? 1 : 0;
    }
  }
  log_msg("media cmd=%s ok=%d", arg, rc);
  free(req);
  void* bg = dispatch_get_global_queue(DARWIN_QOS_CLASS_USER_INITIATED, 0);
  if (bg) dispatch_async_f(bg, NULL, media_followup_refresh_work);
  objc_autoreleasePoolPop(pool);
}

static void scan_control(void) {
  void* pool = objc_autoreleasePoolPush();
  void* fm = msg0(cls_named("NSFileManager"), "defaultManager");
  void* names = msg2(fm, "contentsOfDirectoryAtPath:error:", ns_str(kControlDir), NULL);
  void* sorted = msg1(names, "sortedArrayUsingSelector:", sel("compare:"));
  uintptr_t count = msg_uint0(sorted, "count");

  char pending_launch[256];
  pending_launch[0] = '\0';
  int skipped_launches = 0;

  for (uintptr_t i = 0; i < count; ++i) {
    void* item_pool = objc_autoreleasePoolPush();
    void* name_ns = msg_at(sorted, i);
    const char* name = ns_utf8(name_ns);
    if (name && name[0] != '.' && !msg_bool1(name_ns, "hasSuffix:", ns_str(".part"))) {
      void* path_ns = msg1(ns_str(kControlDir), "stringByAppendingPathComponent:", name_ns);
      const char* cpath = ns_utf8(path_ns);
      char text[512];
      text[0] = '\0';
      if (cpath) {
        int fd = open(cpath, DARWIN_O_RDONLY | DARWIN_O_CLOEXEC);
        if (fd >= 0) {
          long nr = read(fd, text, sizeof text - 1);
          if (nr > 0) text[nr] = '\0';
          close(fd);
        }
        if (unlink(cpath) != 0) {
          log_msg("unlink %s failed: %s", cpath, strerror(*__error()));
        }
      }
      char verb[32];
      char bid[256];
      if (parse_control_text(text, verb, sizeof verb, bid, sizeof bid)) {
        if (strcmp(verb, "uninstall") == 0 || strcmp(verb, "rebuild_ls") == 0) {
          struct uninstall_req* req = (struct uninstall_req*)malloc(sizeof *req);
          if (req) {
            req->is_rebuild = (strcmp(verb, "rebuild_ls") == 0) ? 1 : 0;
            snprintf(req->bid, sizeof req->bid, "%s", bid);
            void* uq = uninstall_queue();
            if (uq) {
              dispatch_async_f(uq, req, uninstall_req_work);
            } else {
              uninstall_req_work(req);
            }
          }
        } else if (strcmp(verb, "launch") == 0) {
          if (pending_launch[0] != '\0') skipped_launches++;
          snprintf(pending_launch, sizeof pending_launch, "%s", bid);
        } else if (strcmp(verb, "terminate") == 0) {
          if (pending_launch[0] != '\0' && strcmp(pending_launch, bid) == 0) {
            pending_launch[0] = '\0';
          }
          terminate_bundle_id(bid);
        } else if (strcmp(verb, "orient_lock") == 0) {
          void* q = orientation_lock_queue();
          if (q) {
            dispatch_async_f(q, (void*)((bid[0] == '1') ? "lock" : "unlock"), set_orient_lock_work);
          }
        } else if (strcmp(verb, "import_photos") == 0) {
          schedule_photo_inbox_scan();
        } else if (strcmp(verb, "media") == 0) {
          struct media_cmd_req* req = (struct media_cmd_req*)malloc(sizeof *req);
          if (req) {
            snprintf(req->arg, sizeof req->arg, "%s", bid);
            void* mq = media_queue();
            if (mq) {
              dispatch_async_f(mq, req, media_cmd_work);
            } else {
              media_cmd_work(req);
            }
          }
        }
      }
    }
    objc_autoreleasePoolPop(item_pool);
  }

  if (skipped_launches > 0) {
    log_msg("coalesced %d duplicate/stale launch commands -> %s", skipped_launches, pending_launch);
  }
  if (pending_launch[0] != '\0') {
    launch_bundle_id(pending_launch);
  }
  objc_autoreleasePoolPop(pool);
}

static void* g_back_sem = NULL;
static volatile int g_back_waiting = 0;
static volatile char g_back_answer = 'N';

static void back_reader_work(void* ctx) {
  (void)ctx;
  int afd = open_wake_fifo(kBackAskFifo);
  for (;;) {
    char buf[16];
    if (afd < 0) {
      sleep(2);
      afd = open_wake_fifo(kBackAskFifo);
      continue;
    }
    long nr = read(afd, buf, sizeof buf);
    if (nr <= 0) {
      if (nr < 0 && *__error() == DARWIN_EINTR) continue;
      close(afd);
      sleep(1);
      afd = open_wake_fifo(kBackAskFifo);
      continue;
    }
    for (long i = 0; i < nr; ++i) {
      if (buf[i] != 'B') continue;
      while (dispatch_semaphore_wait(g_back_sem, DARWIN_DISPATCH_TIME_NOW) == 0) {
      }
      g_back_answer = 'N';
      __sync_lock_test_and_set(&g_back_waiting, 1);
      notify_post("dev.ipabox.back");
      (void)dispatch_semaphore_wait(
          g_back_sem, dispatch_time(DARWIN_DISPATCH_TIME_NOW, 1200000000LL));
      __sync_lock_release(&g_back_waiting);
      char ans = g_back_answer;
      int wfd = open(kBackAnsFifo, DARWIN_O_WRONLY | DARWIN_O_NONBLOCK);
      if (wfd >= 0) {
        (void)write(wfd, &ans, 1);
        close(wfd);
      }
    }
  }
}

static void schedule_back_relay(void) {
  g_back_sem = dispatch_semaphore_create(0);
  if (!g_back_sem) return;
  void* nq = dispatch_queue_create("dev.ipabox.back.notify", NULL);
  if (!nq) return;

  unlink(kBackAskFifo);
  mkfifo(kBackAskFifo, 0666);
  chmod(kBackAskFifo, 0666);
  unlink(kBackAnsFifo);
  mkfifo(kBackAnsFifo, 0666);
  chmod(kBackAnsFifo, 0666);

  int tok_done = 0, tok_swipe = 0, tok_none = 0;
  notify_register_dispatch("dev.ipabox.back.done", &tok_done, nq, ^(int t) {
    (void)t;
    if (__sync_bool_compare_and_swap(&g_back_waiting, 1, 0)) {
      g_back_answer = 'D';
      dispatch_semaphore_signal(g_back_sem);
    }
  });
  notify_register_dispatch("dev.ipabox.back.swipe", &tok_swipe, nq, ^(int t) {
    (void)t;
    if (__sync_bool_compare_and_swap(&g_back_waiting, 1, 0)) {
      g_back_answer = 'S';
      dispatch_semaphore_signal(g_back_sem);
    }
  });
  notify_register_dispatch("dev.ipabox.back.none", &tok_none, nq, ^(int t) {
    (void)t;
    if (__sync_bool_compare_and_swap(&g_back_waiting, 1, 0)) {
      g_back_answer = 'N';
      dispatch_semaphore_signal(g_back_sem);
    }
  });

  void* rq = dispatch_queue_create("dev.ipabox.back.reader", NULL);
  if (!rq) return;
  dispatch_async_f(rq, NULL, back_reader_work);
}

static void control_watcher_work(void* ctx) {
  (void)ctx;
  int cfd = open_wake_fifo(kControlWake);
  for (;;) {
    scan_control();
    char buf[64];
    if (cfd < 0) {
      sleep(2);
      cfd = open_wake_fifo(kControlWake);
    } else {
      long nr = read(cfd, buf, sizeof buf);
      if (nr <= 0 && (nr == 0 || *__error() != DARWIN_EINTR)) {
        close(cfd);
        sleep(1);
        cfd = open_wake_fifo(kControlWake);
      }
    }
  }
}

int main(int argc, char** argv) {
  if (argc == 3 && strcmp(argv[1], kOrientationHelper) == 0) {
    void* pool = objc_autoreleasePoolPush();
    int rc = orientation_lock_helper(argv[2]);
    objc_autoreleasePoolPop(pool);
    return rc;
  }
  void* pool = objc_autoreleasePoolPush();
  dlopen("/System/Library/Frameworks/MobileCoreServices.framework/MobileCoreServices",
         DARWIN_RTLD_NOW);

  mkdir("/private/var/mobile", 0755);
  mkdir("/private/var/mobile/Media", 0755);
  mkdir(kControlDir, 0777);
  chmod(kControlDir, 0777);
  mkdir(kPhotoInboxPath, 0777);
  chmod(kPhotoInboxPath, 0777);
  int lfd = open(kDaemonLogPath, DARWIN_O_WRONLY | DARWIN_O_CREAT | DARWIN_O_TRUNC | DARWIN_O_CLOEXEC,
                 0644);
  if (lfd >= 0) close(lfd);
  log_msg("starting guest control daemon");

  schedule_photo_inbox_scan();
  schedule_media_init();
  schedule_pending_uninstalls();
  schedule_back_relay();
  control_watcher_work(NULL);
  objc_autoreleasePoolPop(pool);
  return 0;
}
