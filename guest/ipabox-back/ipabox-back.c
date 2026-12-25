// SPDX-License-Identifier: GPL-3.0-or-later
// ipabox-back.dylib: bridges Android system back gesture / button into iOS apps, and defaults
// Flutter iOS apps to 8-bit sRGB rendering unless Info.plist explicitly sets FLTEnableWideGamut.
// Ported and adapted from IpaEngine (GPL-3.0-or-later) using zero-capture global blocks.
//
// Back navigation order:
//   1. Dismiss visible on-screen keyboard
//   2. Trigger Cancel action on UIAlertController
//   3. WKWebView goBack (when allowsBackForwardNavigationGestures is enabled)
//   4. FlutterViewController popRoute (waits up to 400ms for SystemNavigator.pop fallback)
//   5. Compose Multiplatform left-edge gesture recognizer (answers kSwipe so host sends swipe)
//   6. Active UISearchController dismissal
//   7. UINavigationController popViewControllerAnimated:
//   8. Modal / sheet dismissViewControllerAnimated: (respecting isModalInPresentation & delegate)
//   9. Any remaining WKWebView goBack

typedef void *id;
typedef void *SEL;
typedef void *Class;
typedef void *Method;
typedef void (*IMP)(void);
typedef signed char BOOL;

extern int gettimeofday(void *tv, void *tz);
extern void *dlsym(void *handle, const char *symbol);
extern unsigned notify_post(const char *name);
extern unsigned notify_register_dispatch(const char *name, int *token, void *queue, void *handler);
extern unsigned long dispatch_time(unsigned long when, long delta);
extern void dispatch_after_f(unsigned long when, void *queue, void *arg, void (*fn)(void *));
extern void *dispatch_get_global_queue(long priority, unsigned long flags);
extern char _dispatch_main_q[];

#define RTLD_DEFAULT ((void *)-2)

static const char kAsk[] = "dev.ipabox.back";
static const char kDone[] = "dev.ipabox.back.done";
static const char kSwipe[] = "dev.ipabox.back.swipe";
static const char kNone[] = "dev.ipabox.back.none";

static id (*getClass)(const char *);
static SEL (*selector)(const char *);
static void *msgSend;
static Method (*instanceMethod)(Class, SEL);
static IMP (*setImplementation)(Method, IMP);
static IMP (*implementation)(Method);
static Class g_nsStringClass;

#define M0(R, o, s) ((R(*)(id, SEL))msgSend)((id)(o), selector(s))
#define M1(R, o, s, T1, a) ((R(*)(id, SEL, T1))msgSend)((id)(o), selector(s), a)
#define M2(R, o, s, T1, a, T2, b) ((R(*)(id, SEL, T1, T2))msgSend)((id)(o), selector(s), a, b)

static int can(id o, const char *s) {
  return o && M1(BOOL, o, "respondsToSelector:", SEL, selector(s));
}

static int is(id o, const char *cls) {
  id c = getClass(cls);
  return o && c && M1(BOOL, o, "isKindOfClass:", id, c);
}

static id get(id o, const char *s) { return can(o, s) ? M0(id, o, s) : 0; }
static long count(id array) { return array ? M0(long, array, "count") : 0; }
static id at(id array, long i) { return M1(id, array, "objectAtIndex:", long, i); }

static volatile BOOL g_keyboard;

static id keyWindow(id app) {
  id scenes = M0(id, M0(id, app, "connectedScenes"), "allObjects"), found = 0;
  for (long i = 0; i < count(scenes); i++) {
    id scene = at(scenes, i);
    if (!is(scene, "UIWindowScene")) continue;
    id w = get(scene, "keyWindow");
    if (w && M0(id, w, "rootViewController")) return w;
    id all = M0(id, scene, "windows");
    for (long j = 0; j < count(all) && !found; j++) {
      w = at(all, j);
      if (!M0(BOOL, w, "isHidden") && M0(double, w, "windowLevel") == 0 &&
          M0(id, w, "rootViewController")) {
        found = w;
      }
    }
  }
  return found;
}

static id topOf(id vc) {
  for (int i = 0; vc && i < 32; i++) {
    id next = M0(id, vc, "presentedViewController");
    if (!next || next == vc || M0(BOOL, next, "isBeingDismissed") || is(next, "UISearchController"))
      break;
    vc = next;
  }
  return vc;
}

static int shown(id vc) {
  if (!M0(BOOL, vc, "isViewLoaded")) return 0;
  id view = M0(id, vc, "view");
  return M0(id, view, "window") && !M0(BOOL, view, "isHidden");
}

static id findController(id vc, int (*fits)(id), int depth) {
  id children = M0(id, vc, "childViewControllers");
  for (long i = count(children); depth < 64 && i-- > 0;) {
    id child = at(children, i);
    id found = shown(child) ? findController(child, fits, depth + 1) : 0;
    if (found) return found;
  }
  return fits(vc) ? vc : 0;
}

static id findView(id view, int (*fits)(id), int depth) {
  if (!view || M0(BOOL, view, "isHidden")) return 0;
  id children = M0(id, view, "subviews");
  for (long i = count(children); depth < 128 && i-- > 0;) {
    id found = findView(at(children, i), fits, depth + 1);
    if (found) return found;
  }
  return fits(view) ? view : 0;
}

static int isFlutter(id vc) { return is(vc, "FlutterViewController") && can(vc, "popRoute"); }

static id activeSearch(id nav) {
  id search = get(get(M0(id, nav, "topViewController"), "navigationItem"), "searchController");
  return search && M0(BOOL, search, "isActive") ? search : 0;
}

static int hasBack(id vc) {
  return is(vc, "UINavigationController") &&
         (count(M0(id, vc, "viewControllers")) > 1 || activeSearch(vc));
}

static int isWebWithBack(id view) { return is(view, "WKWebView") && M0(BOOL, view, "canGoBack"); }

static int isSwipedWeb(id view) {
  return isWebWithBack(view) && M0(BOOL, view, "allowsBackForwardNavigationGestures");
}

static int hasComposeBack(id view) {
  id all = M0(id, view, "gestureRecognizers");
  for (long i = 0; i < count(all); i++) {
    id g = at(all, i);
    if (is(g, "CMPScreenEdgePanGestureRecognizer") && M0(BOOL, g, "isEnabled") &&
        (M0(unsigned long, g, "edges") & 2 /*UIRectEdgeLeft*/))
      return 1;
  }
  return 0;
}

static void cancelAlert(id alert) {
  id actions = M0(id, alert, "actions");
  for (long i = 0; i < count(actions); i++) {
    id action = at(actions, i);
    if (M0(long, action, "style") != 1 /*UIAlertActionStyleCancel*/) continue;
    if (can(alert, "_dismissAnimated:triggeringAction:")) {
      M2(void, alert, "_dismissAnimated:triggeringAction:", BOOL, 1, id, action);
      return;
    }
    struct {
      void *isa;
      int flags, reserved;
      void (*invoke)(void *, id);
    } *handler = get(action, "handler");
    id presenter = M0(id, alert, "presentingViewController");
    if (presenter)
      M2(void, presenter, "dismissViewControllerAnimated:completion:", BOOL, 1, id, 0);
    if (handler) handler->invoke(handler, action);
    return;
  }
}

static void pop(id nav) {
  id search = activeSearch(nav);
  if (search) {
    M1(void, search, "setActive:", BOOL, 0);
    return;
  }
  id gesture = M0(id, nav, "interactivePopGestureRecognizer");
  id item = M0(id, M0(id, nav, "topViewController"), "navigationItem");
  if (gesture && !M0(BOOL, gesture, "isEnabled") && item && M0(BOOL, item, "hidesBackButton"))
    return;
  M1(id, nav, "popViewControllerAnimated:", BOOL, 1);
}

static void dismiss(id vc) {
  if (M0(BOOL, vc, "isModalInPresentation")) return;
  id presentation = M0(id, vc, "presentationController");
  id delegate = presentation ? M0(id, presentation, "delegate") : 0;
  if (can(delegate, "presentationControllerShouldDismiss:") &&
      !M1(BOOL, delegate, "presentationControllerShouldDismiss:", id, presentation)) {
    if (can(delegate, "presentationControllerDidAttemptToDismiss:"))
      M1(void, delegate, "presentationControllerDidAttemptToDismiss:", id, presentation);
    return;
  }
  if (can(delegate, "presentationControllerWillDismiss:"))
    M1(void, delegate, "presentationControllerWillDismiss:", id, presentation);
  id presenter = M0(id, vc, "presentingViewController");
  if (presenter)
    M2(void, presenter, "dismissViewControllerAnimated:completion:", BOOL, 1, id, 0);
  if (can(delegate, "presentationControllerDidDismiss:"))
    M1(void, delegate, "presentationControllerDidDismiss:", id, presentation);
}

static const char *goNative(id root, id top) {
  id nav = findController(top, hasBack, 0);
  if (nav) {
    pop(nav);
    return kDone;
  }
  if (top != root) {
    dismiss(top);
    return kDone;
  }
  id web = findView(M0(id, top, "view"), isWebWithBack, 0);
  if (web) {
    M0(id, web, "goBack");
    return kDone;
  }
  return kNone;
}

enum { kFlutterMs = 400 };
static long g_flutter;
static void (*g_popSystemNavigator)(id, SEL, BOOL);

static id appWindow(void) {
  id cls = getClass("UIApplication");
  id app = cls ? M0(id, cls, "sharedApplication") : 0;
  return app ? keyWindow(app) : 0;
}

static void popSystemNavigator(id self, SEL cmd, BOOL animated) {
  if (!g_flutter) {
    g_popSystemNavigator(self, cmd, animated);
    return;
  }
  g_flutter = 0;
  id window = appWindow(), root = window ? M0(id, window, "rootViewController") : 0;
  notify_post(root ? goNative(root, topOf(root)) : kNone);
}

static void flutterTook(void *arg) {
  if (g_flutter != (long)arg) return;
  g_flutter = 0;
  notify_post(kDone);
}

static int askFlutter(id vc) {
  if (!g_popSystemNavigator) {
    Class c = getClass("FlutterPlatformPlugin");
    Method method = c ? instanceMethod(c, selector("popSystemNavigator:")) : 0;
    if (!method) return 0;
    g_popSystemNavigator = (void (*)(id, SEL, BOOL))setImplementation(method, (IMP)popSystemNavigator);
  }
  static long backs;
  g_flutter = ++backs;
  M0(void, vc, "popRoute");
  dispatch_after_f(dispatch_time(0, kFlutterMs * 1000000L), _dispatch_main_q, (void *)g_flutter,
                   flutterTook);
  return 1;
}

static const char *goBack(void) {
  id window = appWindow(), root = window ? M0(id, window, "rootViewController") : 0;
  if (!root) return kNone;
  if (g_keyboard && M1(BOOL, window, "endEditing:", BOOL, 1)) {
    g_keyboard = 0;
    return kDone;
  }
  id top = topOf(root);
  if (M0(BOOL, top, "isBeingPresented") || M0(id, top, "transitionCoordinator")) return kDone;
  if (is(top, "UIAlertController")) {
    cancelAlert(top);
    return kDone;
  }
  id in = top == root ? window : M0(id, top, "view");
  id web = findView(in, isSwipedWeb, 0);
  if (web) {
    M0(id, web, "goBack");
    return kDone;
  }
  id flutter = findController(top, isFlutter, 0);
  if (flutter && askFlutter(flutter)) return 0;
  if (findView(in, hasComposeBack, 0)) return kSwipe;
  return goNative(root, top);
}

static long nowMs(void) {
  struct {
    long sec;
    int usec;
  } tv;
  gettimeofday(&tv, 0);
  return tv.sec * 1000 + tv.usec / 1000;
}

enum { kLateMs = 1000 };
static void asked(void *arg) {
  if (nowMs() - (long)arg > kLateMs) return;
  id cls = getClass("UIApplication");
  id app = cls ? M0(id, cls, "sharedApplication") : 0;
  if (!app || M0(long, app, "applicationState") == 2 /*background*/ || g_flutter) return;
  const char *answer = goBack();
  if (answer) notify_post(answer);
}

static void observeKeyboard(void) {
  id center = M0(id, getClass("NSNotificationCenter"), "defaultCenter");
  id strCls = getClass("NSString");
  if (!center || !strCls) return;
  id showName = M1(id, strCls, "stringWithUTF8String:", const char *, "UIKeyboardWillShowNotification");
  id hideName = M1(id, strCls, "stringWithUTF8String:", const char *, "UIKeyboardWillHideNotification");
  ((id(*)(id, SEL, id, id, id, id))msgSend)(
      center, selector("addObserverForName:object:queue:usingBlock:"), showName, 0, 0,
      (id)^(id note) {
        (void)note;
        g_keyboard = 1;
      });
  ((id(*)(id, SEL, id, id, id, id))msgSend)(
      center, selector("addObserverForName:object:queue:usingBlock:"), hideName, 0, 0,
      (id)^(id note) {
        (void)note;
        g_keyboard = 0;
      });
}

static void startBackObserver(void *arg) {
  (void)arg;
  if (!getClass("UIApplication") || !getClass("NSNotificationCenter")) return;
  observeKeyboard();
  int token = 0;
  notify_register_dispatch(kAsk, &token, dispatch_get_global_queue(0, 0), ^(int t) {
    (void)t;
    dispatch_after_f(dispatch_time(0, 0), _dispatch_main_q, (void *)nowMs(), asked);
  });
}

static id (*g_infoValue)(id, SEL, id);

static int same(const char *a, const char *b) {
  if (!a || !b) return 0;
  while (*a && *a == *b) ++a, ++b;
  return *a == *b;
}

static id infoValue(id self, SEL cmd, id key) {
  id value = g_infoValue(self, cmd, key);
  if (value || !key) return value;
  if (g_nsStringClass && !M1(BOOL, key, "isKindOfClass:", id, (id)g_nsStringClass)) return 0;
  const char *name = M0(const char *, key, "UTF8String");
  if (!name || !same(name, "FLTEnableWideGamut")) return 0;
  Class numCls = getClass("NSNumber");
  return numCls ? M1(id, (id)numCls, "numberWithBool:", BOOL, 0) : 0;
}

__attribute__((constructor)) static void initIpaBoxBack(void) {
  getClass = (id(*)(const char *))dlsym(RTLD_DEFAULT, "objc_getClass");
  selector = (SEL(*)(const char *))dlsym(RTLD_DEFAULT, "sel_registerName");
  msgSend = dlsym(RTLD_DEFAULT, "objc_msgSend");
  instanceMethod = (Method(*)(Class, SEL))dlsym(RTLD_DEFAULT, "class_getInstanceMethod");
  setImplementation = (IMP(*)(Method, IMP))dlsym(RTLD_DEFAULT, "method_setImplementation");
  implementation = (IMP(*)(Method))dlsym(RTLD_DEFAULT, "method_getImplementation");
  if (!getClass || !selector || !msgSend || !instanceMethod || !setImplementation || !implementation)
    return;
  g_nsStringClass = getClass("NSString");
  Class bundle = getClass("NSBundle");
  Method method = bundle ? instanceMethod(bundle, selector("objectForInfoDictionaryKey:")) : 0;
  if (method) {
    g_infoValue = (id(*)(id, SEL, id))implementation(method);
    setImplementation(method, (IMP)infoValue);
  }
  dispatch_after_f(dispatch_time(0, 0), _dispatch_main_q, 0, startBackObserver);
}
