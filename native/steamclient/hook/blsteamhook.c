// WinHub Steam client bridge (own code).
// Loaded with LD_PRELOAD into Valve's unmodified Linux Steam client. When Steam loads its
// chromehtml.so, the functions that talk to Steam's built-in browser process are redirected
// in memory to this library, which carries the same messages over a local socket to an
// Android WebView. No Steam file on disk is changed.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <unistd.h>
#include <errno.h>
#include <time.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>

static FILE *g_log;
static void L(const char *fmt, ...) {
    if (!g_log) {
        const char *p = getenv("BLSTEAM_LOG");
        g_log = p ? fopen(p, "a") : stderr;
        if (!g_log) g_log = stderr;
    }
    va_list ap; va_start(ap, fmt);
    fprintf(g_log, "[blsteam %d] ", getpid()); vfprintf(g_log, fmt, ap); fputc('\n', g_log); fflush(g_log);
    va_end(ap);
}

// ---- frame queues -------------------------------------------------------------------------
typedef struct Frame { struct Frame *next; uint32_t len; uint8_t data[]; } Frame;
typedef struct { Frame *head, *tail; pthread_mutex_t mu; pthread_cond_t cv; int n; } Queue;
static Queue g_in  = { 0, 0, PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, 0 };
static Queue g_out = { 0, 0, PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, 0 };
static volatile int g_wake;

static void q_put(Queue *q, const void *d, uint32_t len) {
    Frame *f = malloc(sizeof(Frame) + len);
    f->next = 0; f->len = len; memcpy(f->data, d, len);
    pthread_mutex_lock(&q->mu);
    if (q->tail) q->tail->next = f; else q->head = f;
    q->tail = f; q->n++;
    pthread_cond_broadcast(&q->cv);
    pthread_mutex_unlock(&q->mu);
}
static Frame *q_get(Queue *q) {
    pthread_mutex_lock(&q->mu);
    Frame *f = q->head;
    if (f) { q->head = f->next; if (!q->head) q->tail = 0; q->n--; }
    pthread_mutex_unlock(&q->mu);
    return f;
}

// ---- socket to the WebView side -----------------------------------------------------------
static int g_peer = -1;
static pthread_mutex_t g_wmu = PTHREAD_MUTEX_INITIALIZER;

static int write_all(int fd, const void *p, size_t n) {
    const uint8_t *b = p;
    while (n) { ssize_t w = send(fd, b, n, MSG_NOSIGNAL); if (w <= 0) { if (errno == EINTR) continue; return -1; } b += w; n -= w; }
    return 0;
}
static int read_all(int fd, void *p, size_t n) {
    uint8_t *b = p;
    while (n) { ssize_t r = recv(fd, b, n, 0); if (r <= 0) { if (r < 0 && errno == EINTR) continue; return -1; } b += r; n -= r; }
    return 0;
}
static void flush_out_locked(void) {
    Frame *f;
    while (g_peer >= 0 && (f = q_get(&g_out))) {
        if (write_all(g_peer, f->data, f->len) < 0) { close(g_peer); g_peer = -1; }
        free(f);
    }
}
static void *server_thread(void *arg) {
    (void)arg;
    int port = getenv("BLSTEAM_PORT") ? atoi(getenv("BLSTEAM_PORT")) : 57343;
    int s = socket(AF_INET, SOCK_STREAM, 0), one = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a = { 0 }; a.sin_family = AF_INET; a.sin_port = htons(port); a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(s, (struct sockaddr *)&a, sizeof a) < 0 || listen(s, 1) < 0) { L("listen on %d failed: %s", port, strerror(errno)); return 0; }
    L("bridge listening on 127.0.0.1:%d", port);
    for (;;) {
        int c = accept(s, 0, 0);
        if (c < 0) { if (errno == EINTR) continue; break; }
        setsockopt(c, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        L("WebView side connected");
        pthread_mutex_lock(&g_wmu); g_peer = c; flush_out_locked(); pthread_mutex_unlock(&g_wmu);
        for (;;) {
            uint32_t hdr[3];
            if (read_all(c, hdr, 12) < 0) break;
            if (hdr[0] > 0x2000000) { L("bad frame size %u", hdr[0]); break; }
            uint8_t *buf = malloc(12 + hdr[0]);
            memcpy(buf, hdr, 12);
            if (hdr[0] && read_all(c, buf + 12, hdr[0]) < 0) { free(buf); break; }
            q_put(&g_in, buf, 12 + hdr[0]);
            free(buf);
        }
        L("WebView side disconnected");
        pthread_mutex_lock(&g_wmu); if (g_peer == c) g_peer = -1; pthread_mutex_unlock(&g_wmu);
        close(c);
    }
    return 0;
}

// ---- replacements for CChromeIPCClient ----------------------------------------------------
static uintptr_t g_base;
static uintptr_t g_fn_alloc, g_fn_ensure, g_fn_put;
typedef void *(*AllocCmd_t)(void *, uint32_t, uint32_t);
typedef void (*Ensure_t)(void *, int);
typedef void (*Put_t)(void *, const void *, int);

// Message numbers. The app side always speaks the numbering of the reference Steam build. Steam builds
// from December 2026 on (the ones with the newer disconnect form) added three commands to the
// client->browser block and dropped one from the browser->client block, which moved the numbers.
// Measured on build 1797035034: 66->67, 69->71, 88->91, 90->93. Numbers inside the moved range of
// the client->browser block that were not seen are passed up as 1000+n (nothing handles them).
static int g_gen;
static uint32_t to_steam(uint32_t c) {
    if (!g_gen || c < 84) return c;
    if (c <= 117) return c + 3;
    return c + 2;
}
static uint32_t from_steam(uint32_t c) {
    if (!g_gen || c <= 65) return c;
    if (c == 67) return 66;
    if (c == 71) return 69;
    if (c <= 86) return 1000 + c;
    if (c <= 120) return c - 3;
    return c - 2;
}

static uint32_t r_process(void *self) { (void)self; return (uint32_t)getpid(); }
static int r_wait(void *self, int b) {
    (void)self; (void)b;
    struct timespec ts; clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_nsec += 50 * 1000000L; if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
    pthread_mutex_lock(&g_in.mu);
    if (!g_in.head && !g_wake) pthread_cond_timedwait(&g_in.cv, &g_in.mu, &ts);
    g_wake = 0;
    int have = g_in.head != 0;
    pthread_mutex_unlock(&g_in.mu);
    return have;
}
static void r_wake(void *self) {
    (void)self;
    pthread_mutex_lock(&g_in.mu); g_wake = 1; pthread_cond_broadcast(&g_in.cv); pthread_mutex_unlock(&g_in.mu);
}
static int r_receive_descriptor(void *self) { (void)self; return 0; }
static int r_readcmd(void *self, void **out) {
    (void)self;
    *out = 0;
    Frame *f = q_get(&g_in);
    if (!f) return 0;
    uint32_t *h = (uint32_t *)f->data;
    h[1] = to_steam(h[1]);
    uint8_t *c = ((AllocCmd_t)g_fn_alloc)(0, h[1], h[2]);
    ((Ensure_t)g_fn_ensure)(c + 0x10, (int)f->len);
    ((Put_t)g_fn_put)(c + 0x10, f->data, (int)f->len);
    *(uint32_t *)(c + 8) = (uint32_t)getpid();
    *(uint32_t *)(c + 12) = 3;
    if (getenv("BLSTEAM_TRACE")) L("<- cmd %u handle %u size %u (put=%d)", h[1], h[2], h[0], *(int *)(c + 36));
    free(f);
    *out = c;
    return 1;
}
static int g_patched;
static pid_t browser_pid(void);
static int r_start(void *self, const void *opts) { (void)self; (void)opts; L("start(): no browser process is launched (stand-in pid %d)", (int)browser_pid()); return 1; }
static void r_disconnect(void *self) { (void)self; }
static int r_connect(void *self, uint32_t id, const void *p) { (void)id; (void)p; *((uint8_t *)self + 156) = 1; return 1; }
static int r_runframe(void *self) { (void)self; return 1; }
static int r_push(void *self, const uint8_t *cmd) {
    (void)self;
    const uint8_t *base = *(const uint8_t *const *)(cmd + 0x10);
    int put = *(const int *)(cmd + 36);
    if (!base || put < 12) return 1;
    if (getenv("BLSTEAM_TRACE")) L("-> cmd %u handle %u size %u", *(uint32_t *)(base + 4), *(uint32_t *)(base + 8), *(uint32_t *)base);
    uint8_t *copy = 0;
    if (g_gen) {
        uint32_t c = *(const uint32_t *)(base + 4), m = from_steam(c);
        if (m != c && (copy = malloc((size_t)put))) { memcpy(copy, base, (size_t)put); memcpy(copy + 4, &m, 4); base = copy; }
    }
    pthread_mutex_lock(&g_wmu);
    if (g_peer >= 0 && !g_out.head) {
        if (write_all(g_peer, base, (size_t)put) < 0) { close(g_peer); g_peer = -1; q_put(&g_out, base, (uint32_t)put); }
    } else {
        q_put(&g_out, base, (uint32_t)put);
        flush_out_locked();
    }
    pthread_mutex_unlock(&g_wmu);
    free(copy);
    return 1;
}




// ---- lock files ---------------------------------------------------------------------------
// Android app storage refuses hard links. The hidden X display (Xvfb) makes its lock file with one,
// so this library is also preloaded into it: a refused link becomes a rename.
int link(const char *from, const char *to) {
    static int (*real)(const char *, const char *);
    if (!real) real = dlsym(RTLD_NEXT, "link");
    int r = real(from, to);
    if (r < 0 && (errno == EACCES || errno == EPERM)) {
        if (access(to, F_OK) == 0) { errno = EEXIST; return -1; }
        return rename(from, to);
    }
    return r;
}

// ---- connection owner check ------------------------------------------------------------------
// Steam decides whether a websocket peer on 127.0.0.1 is its own browser by running
// "lsof -P -F upnR -i TCP@127.0.0.1:<peer port>". The WebView lives in another Android process
// (and lsof cannot see sockets on Android at all), so for every loopback connection this process
// accepted the query is answered here: owned by the browser stand-in process.
#include <spawn.h>
#include <signal.h>
#include <sys/prctl.h>
static struct { uint16_t src, dst; } g_acc[256];
static unsigned g_acc_n;
static pid_t g_browser_pid;
static void note_accept(int fd) {
    struct sockaddr_in p, me; socklen_t n = sizeof p;
    if (fd < 0 || getpeername(fd, (struct sockaddr *)&p, &n) < 0 || p.sin_family != AF_INET || p.sin_addr.s_addr != htonl(INADDR_LOOPBACK)) return;
    n = sizeof me; memset(&me, 0, sizeof me); getsockname(fd, (struct sockaddr *)&me, &n);
    unsigned i = __sync_fetch_and_add(&g_acc_n, 1) % 256;
    g_acc[i].dst = ntohs(me.sin_port); g_acc[i].src = ntohs(p.sin_port);
}
int accept(int fd, struct sockaddr *a, socklen_t *l) {
    static int (*real)(int, struct sockaddr *, socklen_t *);
    if (!real) real = (int (*)(int, struct sockaddr *, socklen_t *))dlsym(RTLD_NEXT, "accept");
    int r = real(fd, a, l); if (r >= 0 && g_patched) { int e = errno; note_accept(r); errno = e; } return r;
}
int accept4(int fd, struct sockaddr *a, socklen_t *l, int flags) {
    static int (*real)(int, struct sockaddr *, socklen_t *, int);
    if (!real) real = (int (*)(int, struct sockaddr *, socklen_t *, int))dlsym(RTLD_NEXT, "accept4");
    int r = real(fd, a, l, flags); if (r >= 0 && g_patched) { int e = errno; note_accept(r); errno = e; } return r;
}
static pid_t browser_pid(void) {
    if (g_browser_pid > 0 && kill(g_browser_pid, 0) == 0) return g_browser_pid;
    pid_t c = fork();
    if (c == 0) { prctl(PR_SET_PDEATHSIG, SIGKILL); prctl(PR_SET_NAME, "blsteam-browser"); for (int fd = 3; fd < 1024; fd++) close(fd); for (;;) pause(); }
    g_browser_pid = c;
    return c;
}
// Steam runs the query with popen("<lsof path> -P -F upnR -i TCP@127.0.0.1:<port>"). A query about
// a connection this process accepted is answered from the table through a pipe; anything else
// goes to the real popen.
FILE *popen(const char *cmd, const char *type) {
    static FILE *(*real)(const char *, const char *);
    if (!real) real = (FILE *(*)(const char *, const char *))dlsym(RTLD_NEXT, "popen");
    const char *at = (cmd && g_patched && strstr(cmd, "lsof")) ? strstr(cmd, "TCP@") : 0;
    const char *colon = at ? strrchr(at, ':') : 0;
    unsigned port = colon ? (unsigned)atoi(colon + 1) : 0;
    if (port) for (unsigned i = 0; i < 256; i++) if (g_acc[i].src == port) {
        int fds[2]; if (pipe(fds) < 0) break;
        char out[200]; const char *mode = 0;
        // Parent 1, not Steam: a record whose parent is Steam itself is thrown away as an inherited
        // descriptor (tested against client 1792618285).
        pid_t p = browser_pid(), r = 1;
        (void)mode;
        int m = snprintf(out, sizeof out, "p%d\nR%d\nu%d\nn127.0.0.1:%u->127.0.0.1:%u\n", (int)p, (int)r, (int)getuid(), port, (unsigned)g_acc[i].dst);
        if (write(fds[1], out, m) != m) { }
        close(fds[1]);
        L("owner check for port %u answered (p%d R%d)", port, (int)p, (int)r);
        return fdopen(fds[0], "r");
    }
    return real(cmd, type);
}

// ---- file port (bridge port + 1) ----------------------------------------------------------------
// One request per connection: "<absolute path>\n" -> int64 length (-1 = no such file) + the bytes.
// Lets the WebView side read Steam's web files when it cannot open them itself (bench runs with
// Steam in another app's storage). Loopback only; only regular files, no "..".
#include <sys/stat.h>
#include <fcntl.h>
static void *file_conn(void *arg) {
    int c = (int)(intptr_t)arg; char path[2048]; size_t n = 0;
    while (n < sizeof path - 1) { ssize_t r = recv(c, path + n, 1, 0); if (r <= 0) { close(c); return 0; } if (path[n] == '\n') break; n++; }
    path[n] = 0;
    int64_t len = -1; int fd = -1; struct stat st;
    if (path[0] == '/' && !strstr(path, "/../") && (fd = open(path, O_RDONLY | O_CLOEXEC)) >= 0 && fstat(fd, &st) == 0 && S_ISREG(st.st_mode)) len = st.st_size;
    send(c, &len, 8, MSG_NOSIGNAL);
    if (len >= 0) { char buf[65536]; ssize_t r; while ((r = read(fd, buf, sizeof buf)) > 0) { ssize_t o = 0; while (o < r) { ssize_t w = send(c, buf + o, r - o, MSG_NOSIGNAL); if (w <= 0) goto out; o += w; } } }
out:
    if (fd >= 0) close(fd);
    close(c); return 0;
}
static void *file_thread(void *arg) {
    int port = (getenv("BLSTEAM_PORT") ? atoi(getenv("BLSTEAM_PORT")) : 57343) + 1;
    int s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0); int one = 1; setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a; memset(&a, 0, sizeof a); a.sin_family = AF_INET; a.sin_port = htons(port); a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(s, (struct sockaddr *)&a, sizeof a) < 0 || listen(s, 16) < 0) { L("file port %d failed: %s", port, strerror(errno)); return 0; }
    for (;;) { int c = accept4(s, 0, 0, SOCK_CLOEXEC); if (c < 0) continue; pthread_t t; if (pthread_create(&t, 0, file_conn, (void *)(intptr_t)c) == 0) pthread_detach(t); else close(c); }
}

// ---- optional crash report (BLSTEAM_CRASHLOG=1) ---------------------------------------------
#include <signal.h>
#include <sys/syscall.h>
#include <ucontext.h>
static struct sigaction g_old[65];
static void where(const char *tag, uintptr_t a) {
    Dl_info i; if (dladdr((void *)a, &i) && i.dli_fname) L("  %s %s+0x%lx", tag, strrchr(i.dli_fname, '/') ? strrchr(i.dli_fname, '/') + 1 : i.dli_fname, (unsigned long)(a - (uintptr_t)i.dli_fbase));
    else L("  %s %p", tag, (void *)a);
}
static void crash(int sig, siginfo_t *si, void *uc_) {
    ucontext_t *uc = uc_;
    L("CRASH signal %d addr %p code %d from pid %d tid %ld", sig, si->si_addr, si->si_code, si->si_code <= 0 ? si->si_pid : -1, (long)syscall(SYS_gettid));
    where("pc", uc->uc_mcontext.pc); where("lr", uc->uc_mcontext.regs[30]);
    for (int r = 0; r < 4; r++) L("  x%d=%llx", r, (unsigned long long)uc->uc_mcontext.regs[r]);
    uintptr_t *fp = (uintptr_t *)uc->uc_mcontext.regs[29];
    for (int d = 0; d < 24 && fp && !((uintptr_t)fp & 7); d++) { uintptr_t lr = fp[1]; if (!lr) break; where("at", lr); uintptr_t *n = (uintptr_t *)fp[0]; if (n <= fp) break; fp = n; }
    sigaction(sig, &g_old[sig], 0); raise(sig);
}
static void crash_setup(void) {
    if (!getenv("BLSTEAM_CRASHLOG")) return;
    struct sigaction sa; memset(&sa, 0, sizeof sa); sa.sa_sigaction = crash; sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    int sigs[] = { SIGSEGV, SIGBUS, SIGABRT, SIGILL, SIGFPE, SIGTRAP };
    for (size_t k = 0; k < sizeof sigs / sizeof *sigs; k++) sigaction(sigs[k], &sa, &g_old[sigs[k]]);
}


// ---- thread lock list stand-in ----------------------------------------------------------------
// Steam's cross-process locks ask the kernel for the calling thread's robust futex list and stop
// with "robust_list is corrupt" when there is none. Android's app syscall filter blocks
// set_robust_list, so no thread has one. Hand out a private, empty, well-formed list per thread.
#include <stdarg.h>
#include <errno.h>
struct bl_rlist { void *prev; void *list; long futex_offset; void *pending; };
static __thread struct bl_rlist t_rl;
long syscall(long nr, ...) {
    static long (*real)(long, ...);
    if (!real) real = (long (*)(long, ...))dlsym(RTLD_NEXT, "syscall");
    va_list ap; va_start(ap, nr);
    long a = va_arg(ap, long), b = va_arg(ap, long), c = va_arg(ap, long), d = va_arg(ap, long), e = va_arg(ap, long), f = va_arg(ap, long);
    va_end(ap);
    if (nr == SYS_get_robust_list && a == 0 && b && c) {
        void *head = 0; size_t len = 0;
        long r = real(nr, a, &head, &len);
        if (r == 0 && head && len == 24) { *(void **)b = head; *(size_t *)c = len; return 0; }
        if (!t_rl.list) { t_rl.prev = &t_rl.list; t_rl.list = &t_rl.list; t_rl.futex_offset = -32; }
        *(void **)b = &t_rl.list; *(size_t *)c = 24; errno = 0;
        return 0;
    }
    return real(nr, a, b, c, d, e, f);
}

// ---- in-memory redirect -------------------------------------------------------------------
#include "sigs.h"
static void *const g_repl[] = { r_process, r_wait, r_wake, r_receive_descriptor, r_readcmd, r_readcmd,
                                r_start, r_disconnect, r_connect, r_runframe, r_push };
#define N_REPL (sizeof g_repl / sizeof *g_repl)
#define N_SIGS (sizeof g_sigs / sizeof *g_sigs)
static int g_patched;
static pthread_mutex_t g_pmu = PTHREAD_MUTEX_INITIALIZER;
struct Found { uintptr_t base, text, text_len; };

static int find_cb(struct dl_phdr_info *i, size_t sz, void *data) {
    (void)sz;
    if (!i->dlpi_name || !strstr(i->dlpi_name, "chromehtml.so")) return 0;
    struct Found *f = data;
    f->base = i->dlpi_addr;
    for (int k = 0; k < i->dlpi_phnum; k++)
        if (i->dlpi_phdr[k].p_type == PT_LOAD && (i->dlpi_phdr[k].p_flags & PF_X)) {
            f->text = i->dlpi_addr + i->dlpi_phdr[k].p_vaddr; f->text_len = i->dlpi_phdr[k].p_memsz; break;
        }
    return 1;
}
// Finds a function by its masked code signature. Tries the reference offset first, then scans.
static uintptr_t locate1(const struct Found *f, const struct Sig *s, int quiet) {
    const uint32_t *t = (const uint32_t *)f->text; size_t n = f->text_len / 4;
    if (n < SIG_WORDS) return 0;
    size_t hint = (f->base + s->ref_off - f->text) / 4, hit = 0; int hits = 0;
    // Full length first; a newer build may differ late in the window, so fall back to shorter prefixes
    // as long as the match stays unique.
    static const int lens[] = { SIG_WORDS, 10, 6 };
    for (size_t li = 0; li < sizeof lens / sizeof *lens && hits != 1; li++) {
        int W = lens[li]; hits = 0;
        for (size_t pass = 0; pass < 2 && !hits; pass++) {
            size_t lo = pass ? 0 : hint, hi = pass ? n - SIG_WORDS : (hint < n - SIG_WORDS ? hint + 1 : 0);
            for (size_t p = lo; p < hi; p++) {
                if ((t[p] & s->mask[0]) != s->val[0]) continue;
                int k = 1; while (k < W && (t[p + k] & s->mask[k]) == s->val[k]) k++;
                if (k == W) { hit = p; hits++; }
            }
        }
        if (hits == 1 && W != SIG_WORDS) L("%s placed with a %d-word match", s->name, W);
    }
    if (hits != 1) { if (!quiet) L("cannot place %s (%d matches)", s->name, hits); return 0; }
    return f->text + hit * 4;
}
static uintptr_t locate(const struct Found *f, const struct Sig *s) {
    uintptr_t at = locate1(f, s, 1);
    for (const struct Sig *a = g_alt_sigs; !at && a->name; a++)
        if (!strcmp(a->name, s->name) && (at = locate1(f, a, 1))) { g_gen = 1; L("%s found in its newer form (newer message numbers)", s->name); }
    return at ? at : locate1(f, s, 0);
}
static void try_patch(void) {
    if (getenv("BLSTEAM_NOPATCH")) { if (!g_patched) { g_patched = 1; crash_setup(); L("patching skipped (BLSTEAM_NOPATCH)"); } return; }
    if (g_patched) return;
    pthread_mutex_lock(&g_pmu);
    struct Found f = { 0, 0, 0 };
    if (!g_patched) dl_iterate_phdr(find_cb, &f);
    if (f.base && f.text && !g_patched) {
        uintptr_t at[N_SIGS]; int ok = 1;
        for (size_t k = 0; k < N_SIGS; k++) { at[k] = locate(&f, &g_sigs[k]); if (!at[k]) ok = 0; }
        if (!ok) { L("this Steam build is not known to the bridge; leaving Steam untouched"); g_patched = -1; }
        else {
            g_base = f.base;
            g_fn_alloc = at[N_REPL]; g_fn_ensure = at[N_REPL + 1]; g_fn_put = at[N_REPL + 2];
            long pg = sysconf(_SC_PAGESIZE);
            for (size_t k = 0; k < N_REPL; k++) {
                uint8_t *p = (uint8_t *)at[k];
                uintptr_t a = (uintptr_t)p & ~(uintptr_t)(pg - 1);
                size_t len = ((uintptr_t)p + 16 - a + pg - 1) & ~(size_t)(pg - 1);
                if (mprotect((void *)a, len, PROT_READ | PROT_WRITE | PROT_EXEC) < 0) { L("mprotect: %s", strerror(errno)); continue; }
                uint32_t code[2] = { 0x58000050, 0xd61f0200 }; // ldr x16, #8 ; br x16
                memcpy(p, code, 8); memcpy(p + 8, &g_repl[k], 8);
                __builtin___clear_cache((char *)p, (char *)p + 16);
                mprotect((void *)a, len, PROT_READ | PROT_EXEC);
            }
            g_patched = 1;
            crash_setup();
            L("browser link redirected (chromehtml.so at %p, push at +0x%lx)", (void *)f.base, (unsigned long)(at[10] - f.base));
            pthread_t t; pthread_create(&t, 0, server_thread, 0); pthread_detach(t);
            if (getenv("BLSTEAM_FILEPORT")) { pthread_t f2; pthread_create(&f2, 0, file_thread, 0); pthread_detach(f2); }
        }
    }
    pthread_mutex_unlock(&g_pmu);
}

void *dlopen(const char *file, int mode) {
    static void *(*real)(const char *, int);
    if (!real) real = dlsym(RTLD_NEXT, "dlopen");
    void *h = real(file, mode);
    if (h && file && strstr(file, "chromehtml")) try_patch();
    return h;
}
void *dlmopen(Lmid_t id, const char *file, int mode) {
    static void *(*real)(Lmid_t, const char *, int);
    if (!real) real = dlsym(RTLD_NEXT, "dlmopen");
    void *h = real(id, file, mode);
    if (h && file && strstr(file, "chromehtml")) try_patch();
    return h;
}
