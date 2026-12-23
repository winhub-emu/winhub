/*
 * libGL stand-in for the in-app Steam client screen.
 *
 * Valve's Linux Steam creates an OpenGL window at start and will not run without one, but in this
 * mode nothing it draws there is ever shown: the interface is drawn by Android WebViews. A real
 * software OpenGL stack (Mesa + LLVM) is about 240 MB on disk for that one hidden window. This
 * library answers the same calls and draws nothing.
 *
 * Every OpenGL name Steam can ask for (names.txt) is exported. The few whose answers Steam acts
 * on are written out below; the rest share one function that does nothing and returns 0.
 * Build: see build.sh.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>

typedef struct _XDisplay Display;
typedef unsigned long XID;
typedef struct { void *visual; XID visualid; int screen; int depth; int c_class;
                 unsigned long red_mask, green_mask, blue_mask; int colormap_size, bits_per_rgb; } XVisualInfo;

long bl_gl_nothing(void) { return 0; }

static Display *cur_dpy; static XID cur_draw; static void *cur_ctx;
static int fbconfig_tag;

/* The display's default visual, asked from the libX11 Steam already has loaded. */
static XVisualInfo *default_visual(Display *dpy, int screen) {
    XVisualInfo *(*get)(Display *, long, XVisualInfo *, int *) = dlsym(RTLD_DEFAULT, "XGetVisualInfo");
    void *(*defvis)(Display *, int) = dlsym(RTLD_DEFAULT, "XDefaultVisual");
    XID (*visid)(void *) = dlsym(RTLD_DEFAULT, "XVisualIDFromVisual");
    if (!get || !defvis || !visid || !dpy) return NULL;
    XVisualInfo want; memset(&want, 0, sizeof want);
    want.visualid = visid(defvis(dpy, screen)); want.screen = screen;
    int n = 0;
    return get(dpy, 0x1 | 0x2 /* VisualIDMask | VisualScreenMask */, &want, &n);
}

int glXQueryExtension(Display *d, int *eb, int *ev) { if (eb) *eb = 0; if (ev) *ev = 0; return 1; }
int glXQueryVersion(Display *d, int *maj, int *min) { if (maj) *maj = 1; if (min) *min = 4; return 1; }
const char *glXQueryExtensionsString(Display *d, int s) { return ""; }
const char *glXGetClientString(Display *d, int n) { return n == 2 /* GLX_VERSION */ ? "1.4" : n == 1 ? "WinHub" : ""; }
const char *glXQueryServerString(Display *d, int s, int n) { return glXGetClientString(d, n); }
XVisualInfo *glXChooseVisual(Display *d, int screen, int *attrs) { return default_visual(d, screen); }
void **glXChooseFBConfig(Display *d, int screen, const int *attrs, int *n) {
    void **list = malloc(sizeof(void *)); if (!list) { if (n) *n = 0; return NULL; }
    list[0] = &fbconfig_tag; if (n) *n = 1; return list;
}
void **glXGetFBConfigs(Display *d, int screen, int *n) { return glXChooseFBConfig(d, screen, NULL, n); }
XVisualInfo *glXGetVisualFromFBConfig(Display *d, void *cfg) {
    int (*defscr)(Display *) = dlsym(RTLD_DEFAULT, "XDefaultScreen");
    return default_visual(d, defscr ? defscr(d) : 0);
}
int glXGetFBConfigAttrib(Display *d, void *cfg, int attr, int *v) {
    if (v) switch (attr) {
        case 0x8012: case 8: case 9: case 10: case 11: *v = 8; break;   /* GLX_BUFFER_SIZE-ish, RGBA sizes */
        case 5: *v = 1; break;                                           /* GLX_DOUBLEBUFFER */
        case 12: *v = 24; break; case 13: *v = 8; break;                 /* depth, stencil */
        case 0x8010: *v = 1; break; case 0x8011: *v = 1; break;          /* drawable type window, render type rgba */
        default: *v = 0;
    }
    return 0;
}
int glXGetConfig(Display *d, XVisualInfo *vis, int attr, int *v) { if (v) *v = (attr == 1 /* GLX_USE_GL */ || attr == 4 || attr == 5) ? 1 : 8; return 0; }
void *glXCreateContext(Display *d, XVisualInfo *v, void *share, int direct) { return malloc(16); }
void *glXCreateNewContext(Display *d, void *cfg, int type, void *share, int direct) { return malloc(16); }
void *glXCreateContextAttribsARB(Display *d, void *cfg, void *share, int direct, const int *attrs) { return malloc(16); }
void glXDestroyContext(Display *d, void *ctx) { if (ctx == cur_ctx) cur_ctx = NULL; free(ctx); }
int glXMakeCurrent(Display *d, XID draw, void *ctx) { cur_dpy = d; cur_draw = draw; cur_ctx = ctx; return 1; }
int glXMakeContextCurrent(Display *d, XID draw, XID read, void *ctx) { return glXMakeCurrent(d, draw, ctx); }
void *glXGetCurrentContext(void) { return cur_ctx; }
Display *glXGetCurrentDisplay(void) { return cur_dpy; }
XID glXGetCurrentDrawable(void) { return cur_draw; }
int glXIsDirect(Display *d, void *ctx) { return 1; }
XID glXCreateWindow(Display *d, void *cfg, XID win, const int *attrs) { return win; }
void *glXGetProcAddress(const unsigned char *name) { return dlsym(RTLD_DEFAULT, (const char *)name); }
void *glXGetProcAddressARB(const unsigned char *name) { return glXGetProcAddress(name); }

const unsigned char *glGetString(unsigned name) {
    switch (name) {
        case 0x1F00: return (const unsigned char *)"WinHub";
        case 0x1F01: return (const unsigned char *)"No display (interface is drawn by the app)";
        case 0x1F02: return (const unsigned char *)"2.1 WinHub";
        case 0x8B8C: return (const unsigned char *)"1.20";
        default: return (const unsigned char *)"";
    }
}
const unsigned char *glGetStringi(unsigned name, unsigned i) { return (const unsigned char *)""; }
void glGetIntegerv(unsigned name, int *v) {
    if (!v) return;
    switch (name) {
        case 0x0D33: case 0x84E8: case 0x851C: *v = 4096; break;        /* max texture sizes */
        case 0x0BA2: v[0] = v[1] = 0; v[2] = 1280; v[3] = 800; break;   /* GL_VIEWPORT */
        case 0x0D3A: v[0] = v[1] = 4096; break;                         /* GL_MAX_VIEWPORT_DIMS */
        case 0x84E2: case 0x8872: *v = 8; break;                        /* texture units */
        case 0x821B: *v = 2; break; case 0x821C: *v = 1; break;         /* major, minor */
        default: *v = 0;
    }
}
static unsigned next_name = 1;
static void names(int n, unsigned *out) { for (int i = 0; out && i < n; i++) out[i] = next_name++; }
void glGenTextures(int n, unsigned *o) { names(n, o); }
void glGenBuffers(int n, unsigned *o) { names(n, o); }
void glGenFramebuffers(int n, unsigned *o) { names(n, o); }
void glGenRenderbuffers(int n, unsigned *o) { names(n, o); }
void glGenVertexArrays(int n, unsigned *o) { names(n, o); }
void glGenQueries(int n, unsigned *o) { names(n, o); }
unsigned glCreateShader(unsigned t) { return next_name++; }
unsigned glCreateProgram(void) { return next_name++; }
unsigned char glIsTexture(unsigned t) { return t != 0; }
unsigned glCheckFramebufferStatus(unsigned t) { return 0x8CD5; }
unsigned glCheckFramebufferStatusEXT(unsigned t) { return 0x8CD5; }
void glGetShaderiv(unsigned s, unsigned p, int *v) { if (v) *v = (p == 0x8B81 /* compile status */) ? 1 : 0; }
void glGetProgramiv(unsigned s, unsigned p, int *v) { if (v) *v = (p == 0x8B82 || p == 0x8B83 /* link, validate */) ? 1 : 0; }
void glGetFloatv(unsigned name, float *v) { if (v) *v = 0; }
void glGetBooleanv(unsigned name, unsigned char *v) { if (v) *v = 0; }
void glReadPixels(int x, int y, int w, int h, unsigned f, unsigned t, void *p) {}
