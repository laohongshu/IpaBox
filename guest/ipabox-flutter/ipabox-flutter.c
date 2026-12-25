// SPDX-License-Identifier: GPL-3.0-or-later
// ipabox-flutter.dylib: defaults Flutter iOS apps to 8-bit sRGB rendering unless Info.plist
// explicitly specifies FLTEnableWideGamut.
//
// Flutter's iOS engine queries -[NSBundle objectForInfoDictionaryKey:@"FLTEnableWideGamut"] at
// startup and defaults to 16-bit/channel wide-gamut surfaces (8 bytes/pixel, often with 4x MSAA)
// when the key is absent. Because the container panel displays 8-bit color, disabling implicit
// wide-gamut cuts pixel bandwidth in half and boosts scrolling FPS by 3-5x on mobile GPUs.

typedef void *id;
typedef void *SEL;
typedef void *Class;
typedef void *Method;
typedef void (*IMP)(void);
typedef signed char BOOL;

extern void *dlsym(void *handle, const char *symbol);

#define RTLD_DEFAULT ((void *)-2)

static id (*getClass)(const char *);
static SEL (*selector)(const char *);
static void *msgSend;
static Class g_nsStringClass;
static id (*g_origInfoValue)(id, SEL, id);

#define M0(R, o, s) ((R(*)(id, SEL))msgSend)((id)(o), selector(s))
#define M1(R, o, s, T1, a) ((R(*)(id, SEL, T1))msgSend)((id)(o), selector(s), a)

static int same(const char *a, const char *b) {
  if (!a || !b) return 0;
  while (*a && *a == *b) ++a, ++b;
  return *a == *b;
}

static id ipaboxInfoValue(id self, SEL cmd, id key) {
  id value = g_origInfoValue(self, cmd, key);
  if (value || !key) return value;
  if (g_nsStringClass && !M1(BOOL, key, "isKindOfClass:", id, (id)g_nsStringClass)) return 0;
  const char *name = M0(const char *, key, "UTF8String");
  if (!name || !same(name, "FLTEnableWideGamut")) return 0;
  Class numCls = getClass("NSNumber");
  return numCls ? M1(id, (id)numCls, "numberWithBool:", BOOL, 0) : 0;
}

__attribute__((constructor)) static void initIpaBoxFlutter(void) {
  getClass = (id(*)(const char *))dlsym(RTLD_DEFAULT, "objc_getClass");
  selector = (SEL(*)(const char *))dlsym(RTLD_DEFAULT, "sel_registerName");
  msgSend = dlsym(RTLD_DEFAULT, "objc_msgSend");
  Method (*instanceMethod)(Class, SEL) =
      (Method(*)(Class, SEL))dlsym(RTLD_DEFAULT, "class_getInstanceMethod");
  IMP (*setImpl)(Method, IMP) = (IMP(*)(Method, IMP))dlsym(RTLD_DEFAULT, "method_setImplementation");
  IMP (*getImpl)(Method) = (IMP(*)(Method))dlsym(RTLD_DEFAULT, "method_getImplementation");
  if (!getClass || !selector || !msgSend || !instanceMethod || !setImpl || !getImpl) return;

  g_nsStringClass = getClass("NSString");
  Class bundleCls = getClass("NSBundle");
  Method m = bundleCls ? instanceMethod(bundleCls, selector("objectForInfoDictionaryKey:")) : 0;
  if (!m) return;
  g_origInfoValue = (id(*)(id, SEL, id))getImpl(m);
  setImpl(m, (IMP)ipaboxInfoValue);
}
