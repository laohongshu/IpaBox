// SPDX-License-Identifier: GPL-3.0-or-later
// ipa-register.dylib: incremental single-app LaunchServices registration for idroid-installd.
// Ported and adapted from IpaEngine (GPL-3.0-or-later).
//
// After each IPA install, idroid-installd calls:
//   -[LSApplicationWorkspace _LSPrivateRebuildApplicationDatabasesForSystemApps:YES internal:NO user:NO]
//   -[LSApplicationWorkspace applicationIsInstalled:ident]
// Rebuilding the entire database takes ~55-85s. When weakly linked into idroid-installd, this
// library defers the full rebuild until applicationIsInstalled: supplies the target bundle ID,
// then registers just that containerized app (and its extensions) via ICLWorkspace + LSInstallInfo.
// If single-app registration fails or the app was removed, it transparently falls back to the
// original full database rebuild.

typedef unsigned long size_t;
typedef long ssize_t;
typedef void *id;
typedef void *SEL;
typedef void *Class;
typedef void *Method;
typedef void (*IMP)(void);
typedef signed char BOOL;

extern void *dlopen(const char *path, int mode);
extern void *dlsym(void *handle, const char *symbol);
extern int open(const char *path, int flags, ...);
extern ssize_t write(int fd, const void *buf, size_t n);
extern int close(int fd);
extern int vsnprintf(char *buf, size_t n, const char *fmt, __builtin_va_list ap);
extern int gettimeofday(void *tv, void *tz);
extern void *pthread_self(void);

#define RTLD_NOW 0x2
#define RTLD_DEFAULT ((void *)-2)
#define O_WRONLY 1
#define O_APPEND 0x8
#define O_CREAT 0x200

static const char kLog[] = "/private/var/tmp/ipa-register.log";
static const char kCoreServices[] = "/System/Library/Frameworks/CoreServices.framework/CoreServices";
static const char kContent[] =
    "/System/Library/PrivateFrameworks/InstalledContentLibrary.framework/InstalledContentLibrary";
static const char kRebuild[] = "_LSPrivateRebuildApplicationDatabasesForSystemApps:internal:user:";
static const char kInstalled[] = "applicationIsInstalled:";
static const char kRecords[] = "containerizedAppBundleRecordsForIdentity:inDomain:options:withError:";
static const char kRegister[] =
    "registerContainerizedApplicationWithInstallInfo:operationUUID:requestContext:saveObserver:registrationError:";
// MIInstallationDomainSystemShared: MCMAppContainer domain used by idroid-installd.
enum { kDomain = 2 };

static id (*getClass)(const char *);
static SEL (*selector)(const char *);
static void *msgSend;

#define M0(R, o, s) ((R(*)(id, SEL))msgSend)((id)(o), selector(s))
#define M1(R, o, s, T1, a) ((R(*)(id, SEL, T1))msgSend)((id)(o), selector(s), a)

typedef BOOL (*RebuildFn)(id, SEL, BOOL, BOOL, BOOL);
typedef BOOL (*InstalledFn)(id, SEL, id);
static RebuildFn g_rebuild;
static InstalledFn g_installed;
static void *volatile g_waiting;

static long nowMs(void) {
  struct {
    long sec;
    int usec;
  } tv;
  gettimeofday(&tv, 0);
  return tv.sec * 1000 + tv.usec / 1000;
}

static void rlog(const char *fmt, ...) {
  char buf[512];
  __builtin_va_list ap;
  __builtin_va_start(ap, fmt);
  int n = vsnprintf(buf, sizeof buf - 1, fmt, ap);
  __builtin_va_end(ap);
  if (n < 0) return;
  if (n > (int)sizeof buf - 2) n = (int)sizeof buf - 2;
  buf[n++] = '\n';
  int fd = open(kLog, O_WRONLY | O_APPEND | O_CREAT, 0644);
  if (fd < 0) return;
  (void)write(fd, buf, (size_t)n);
  close(fd);
}

static int can(id o, const char *s) {
  if (o && M1(BOOL, o, "respondsToSelector:", SEL, selector(s))) return 1;
  rlog("missing selector: %s", s);
  return 0;
}

static const char *text(id o) {
  id s = o ? M0(id, o, "description") : 0;
  const char *c = s ? M0(const char *, s, "UTF8String") : 0;
  return c ? c : "?";
}

static int same(const char *a, const char *b) {
  if (!a || !b) return 0;
  while (*a && *a == *b) a++, b++;
  return *a == *b;
}

// Strip leading /private so /var/... and /private/var/... compare equal.
static const char *pathOf(id url) {
  id path = url ? M0(id, url, "path") : 0;
  const char *p = path ? M0(const char *, path, "UTF8String") : 0;
  static const char kPrivate[] = "/private/";
  if (!p) return 0;
  int i = 0;
  while (kPrivate[i] && p[i] == kPrivate[i]) i++;
  return kPrivate[i] ? p : p + i - 1;
}

static int registered(id ident, id record) {
  id proxy = M1(id, getClass("LSApplicationProxy"), "applicationProxyForIdentifier:", id, ident);
  if (!can(proxy, "bundleURL") || !can(proxy, "bundleVersion")) return 0;
  if (!same(pathOf(M0(id, proxy, "bundleURL")), pathOf(M0(id, record, "bundleURL")))) return 0;
  id build = M0(id, record, "bundleVersion"), now = M0(id, proxy, "bundleVersion");
  return !build || (now && M1(BOOL, now, "isEqual:", id, build));
}

static int registerApp(id ws, id ident) {
  dlopen(kContent, RTLD_NOW);
  id content = getClass("ICLWorkspace"), identities = getClass("MIAppIdentity"), infos = getClass("LSInstallInfo");
  if (!ident || !content || !identities || !infos) {
    rlog("missing class: %s",
         !content ? "ICLWorkspace" : !identities ? "MIAppIdentity" : !infos ? "LSInstallInfo" : "bundleID");
    return 0;
  }
  id source = M0(id, content, "defaultWorkspace");
  if (!can(source, kRecords) || !can(ws, kRegister)) return 0;

  id identity = M0(id, identities, "alloc");
  if (!can(identity, "initWithBundleID:")) return 0;
  identity = M1(id, identity, "initWithBundleID:", id, ident);
  id err = 0;
  id records = ((id(*)(id, SEL, id, unsigned long, id, id *))msgSend)(source, selector(kRecords), identity,
                                                                      kDomain, 0, &err);
  M0(void, identity, "release");
  if (!records || !M0(unsigned long, records, "count")) {
    rlog("%s: no records: %s", text(ident), text(err));
    return 0;
  }

  id info = M0(id, infos, "alloc");
  if (!can(info, "initWithICLBundleRecordsInferringPersonas:")) return 0;
  info = M1(id, info, "initWithICLBundleRecordsInferringPersonas:", id, records);
  id record = can(info, "appOrPlaceholderRecord") ? M0(id, info, "appOrPlaceholderRecord") : 0;
  int ok = 0;
  if (!can(record, "isPlaceholder") || M0(BOOL, record, "isPlaceholder")) {
    rlog("%s: no non-placeholder app record", text(ident));
  } else {
    err = 0;
    ((id(*)(id, SEL, id, id, id, id, id *))msgSend)(ws, selector(kRegister), info,
                                                    M0(id, getClass("NSUUID"), "UUID"), 0, 0, &err);
    if (err) {
      rlog("%s: register error: %s", text(ident), text(err));
    } else if (!(ok = registered(ident, record))) {
      rlog("%s: registered, but proxy path/build mismatch", text(ident));
    }
  }
  if (info) M0(void, info, "release");
  return ok;
}

static BOOL rebuild(id self, SEL cmd, BOOL system, BOOL internal, BOOL user) {
  if (!system || internal || user || !__sync_bool_compare_and_swap(&g_waiting, (void *)0, pthread_self())) {
    return g_rebuild(self, cmd, system, internal, user);
  }
  return 1;
}

static BOOL isInstalled(id self, SEL cmd, id ident) {
  void *me = pthread_self();
  if (__sync_bool_compare_and_swap(&g_waiting, me, (void *)0)) {
    long t0 = nowMs();
    int alone = registerApp(self, ident);
    BOOL ok = alone || g_rebuild(self, selector(kRebuild), 1, 0, 0);
    rlog("%s: %s in %ld ms", text(ident),
         alone ? "registered" : ok ? "all apps registered (fallback)" : "rebuild failed", nowMs() - t0);
  }
  return g_installed(self, cmd, ident);
}

__attribute__((constructor)) static void initIpaRegister(void) {
  dlopen(kCoreServices, RTLD_NOW);
  getClass = (id(*)(const char *))dlsym(RTLD_DEFAULT, "objc_getClass");
  selector = (SEL(*)(const char *))dlsym(RTLD_DEFAULT, "sel_registerName");
  msgSend = dlsym(RTLD_DEFAULT, "objc_msgSend");
  Method (*method)(Class, SEL) = (Method(*)(Class, SEL))dlsym(RTLD_DEFAULT, "class_getInstanceMethod");
  IMP (*replace)(Method, IMP) = (IMP(*)(Method, IMP))dlsym(RTLD_DEFAULT, "method_setImplementation");
  IMP (*implementation)(Method) = (IMP(*)(Method))dlsym(RTLD_DEFAULT, "method_getImplementation");
  if (!getClass || !selector || !msgSend || !method || !replace || !implementation) return;
  Class ws = getClass("LSApplicationWorkspace");
  Method all = ws ? method(ws, selector(kRebuild)) : 0;
  Method one = ws ? method(ws, selector(kInstalled)) : 0;
  if (!all || !one) {
    rlog("missing LSApplicationWorkspace methods");
    return;
  }
  g_rebuild = (RebuildFn)implementation(all);
  g_installed = (InstalledFn)implementation(one);
  replace(one, (IMP)isInstalled);
  replace(all, (IMP)rebuild);
}
