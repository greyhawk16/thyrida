// 잠글 때 이 프로세스의 메모리를 0으로 덮어쓰고 끝낸다.
//
// 리눅스는 끝난 프로세스의 메모리를 다른 곳에 내줄 때에야 지운다. 그냥 끝내면 대화와 열쇠가
// 빈 메모리에 남고, 바로 메모리를 뜨면 나온다. JVM 안에서는 이미 복사된 문자열을 지울 수 없다.
//
// 1. 다른 스레드를 신호 처리기 안에 세운다. 덮어쓴 메모리를 건드려 죽는 스레드도 같은 곳에 세운다.
// 2. 쓸 수 있는 메모리 구역마다 실제로 쓰인 페이지만 덮어쓴다. 예약만 한 구역까지 쓰면 메모리가 모자란다.
// 3. SIGKILL로 끝낸다. 도중에 멈추면 알람이 끝낸다.
//
// 덮어쓰기 시작한 뒤에는 libc의 전역 변수도 0이 되므로 시스템 호출을 직접 부른다.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#define PARK_SIGNAL (SIGRTMAX - 3)
#define LIMIT_SECONDS 3

static long call(long n, long a, long b, long c, long d) {
#if defined(__aarch64__)
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory", "cc");
    return x0;
#elif defined(__x86_64__)
    register long r10 __asm__("r10") = d;
    long result;
    __asm__ volatile("syscall" : "=a"(result) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10) : "rcx", "r11", "memory");
    return result;
#else
#error "unsupported architecture"
#endif
}

// 커널이 받는 형식. libc의 sigaction은 ART가 가로채므로 쓰지 않는다.
struct kernel_sigaction {
    void (*handler)(int);
    unsigned long flags;
    void (*restorer)(void);
    uint64_t mask;
};

static char maps[4 << 20];
static uint64_t pages[4096];
static volatile int parked;

static void park(int signal) {
    (void)signal;
    __atomic_add_fetch(&parked, 1, __ATOMIC_SEQ_CST);
    for (;;) call(SYS_ppoll, 0, 0, 0, 0);
}

static void on_signal(int signal, void (*handler)(int)) {
    struct kernel_sigaction action = {handler, 0x04000000 /* SA_RESTORER */, (void (*)(void))park, ~0ULL};
    call(SYS_rt_sigaction, signal, (long)&action, 0, 8);
}

static void park_others(void) {
    const pid_t me = (pid_t)syscall(SYS_gettid);
    // 세우는 사이에 새로 생긴 스레드까지 두 번 훑는다.
    for (int pass = 0; pass < 2; pass++) {
        int before = parked, sent = 0;
        DIR *tasks = opendir("/proc/self/task");
        if (tasks == NULL) return;
        static pid_t done[4096];
        static int count;
        for (struct dirent *e; (e = readdir(tasks)) != NULL;) {
            const pid_t tid = atoi(e->d_name);
            int seen = tid == 0 || tid == me;
            for (int i = 0; i < count; i++) seen |= done[i] == tid;
            if (seen || count == 4096) continue;
            done[count++] = tid;
            if (syscall(SYS_tgkill, getpid(), tid, PARK_SIGNAL) == 0) sent++;
        }
        closedir(tasks);
        // 신호를 막아 둔 스레드는 기다려도 서지 않는다. 덮어쓴 메모리를 건드리면 그때 선다.
        const struct timespec tick = {0, 1000000};
        for (int i = 0; i < 100 && parked < before + sent; i++) nanosleep(&tick, NULL);
    }
}

static uint64_t hex(const char **p) {
    uint64_t v = 0;
    for (;; (*p)++) {
        const char c = **p;
        if (c >= '0' && c <= '9') v = v << 4 | (uint64_t)(c - '0');
        else if (c >= 'a' && c <= 'f') v = v << 4 | (uint64_t)(c - 'a' + 10);
        else return v;
    }
}

static int starts(const char *s, const char *prefix) {
    while (*prefix != 0) if (*s++ != *prefix++) return 0;
    return 1;
}

static int contains(const char *s, const char *word) {
    for (; *s != '\n' && *s != 0; s++) if (starts(s, word)) return 1;
    return 0;
}

static void zero(uintptr_t at, size_t size) {
    for (volatile uint64_t *p = (volatile uint64_t *)at, *end = (volatile uint64_t *)(at + size); p < end; p++) *p = 0;
}

// 쓰인 페이지만 고른다. pagemap의 63번은 메모리에, 62번은 스왑에 있다는 표시다.
static void wipe_area(uintptr_t from, uintptr_t to, int pagemap, size_t page) {
    const size_t batch = sizeof(pages) / sizeof(pages[0]);
    for (uintptr_t at = from; at < to; at += batch * page) {
        const size_t n = (to - at) / page < batch ? (to - at) / page : batch;
        const long got = pagemap < 0 ? -1 : call(SYS_pread64, pagemap, (long)pages, (long)(n * 8), (long)(at / page * 8));
        if (got == (long)(n * 8)) {
            for (size_t i = 0; i < n; i++) if (pages[i] >> 62 != 0) zero(at + i * page, page);
        } else {
            unsigned char *in = (unsigned char *)pages;
            if (call(SYS_mincore, (long)at, (long)(n * page), (long)in, 0) != 0) continue;
            for (size_t i = 0; i < n; i++) if (in[i] & 1) zero(at + i * page, page);
        }
    }
}

static void *wipe(void *unused) {
    char here = 0;
    const size_t page = (size_t)sysconf(_SC_PAGESIZE);
    const pid_t pid = getpid();

    on_signal(SIGALRM, SIG_DFL);
    alarm(LIMIT_SECONDS);
    const int crashes[] = {SIGSEGV, SIGBUS, SIGILL, SIGTRAP, SIGFPE, SIGABRT, SIGSYS, PARK_SIGNAL};
    for (size_t i = 0; i < sizeof(crashes) / sizeof(crashes[0]); i++) on_signal(crashes[i], park);
    park_others();

    const int pagemap = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    const int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    size_t size = 0;
    for (ssize_t n; fd >= 0 && size < sizeof(maps) - 1 && (n = read(fd, maps + size, sizeof(maps) - 1 - size)) > 0;) size += (size_t)n;
    maps[size] = 0;

    // 여기부터 libc를 부르지 않는다. "시작-끝 rw-p 오프셋 장치 번호 이름"
    for (const char *p = maps; *p != 0;) {
        const uintptr_t from = hex(&p);
        p++;
        const uintptr_t to = hex(&p);
        const char *mode = p + 1;
        const char *name = mode + 4;
        for (int field = 0; field < 3; field++) {
            while (*name == ' ') name++;
            while (*name != ' ' && *name != '\n' && *name != 0) name++;
        }
        while (*name == ' ') name++;
        while (*p != '\n' && *p != 0) p++;
        if (*p == '\n') p++;

        if (mode[0] != 'r' || mode[1] != 'w') continue;
        // 이 함수가 쓰고 있는 스택과 전역 변수. 대화나 열쇠가 들어온 적이 없다.
        const uintptr_t mine[] = {(uintptr_t)&here, (uintptr_t)maps, (uintptr_t)pages, (uintptr_t)&parked};
        int keep = 0;
        for (size_t i = 0; i < sizeof(mine) / sizeof(mine[0]); i++) keep |= mine[i] >= from && mine[i] < to;
        // 장치나 다른 프로세스와 함께 쓰는 메모리는 건드리지 않는다. ART의 힙은 공유로 잡혀 있어도 이 앱만 쓴다.
        if (starts(name, "/dev/") && !starts(name, "/dev/ashmem")) keep = 1;
        if (mode[3] == 's' && (!contains(name, "dalvik") || contains(name, "zygote") || contains(name, "jit"))) keep = 1;
        if (!keep) wipe_area(from, to, pagemap, page);
    }
#ifdef WIPE_HOLD
    for (;;) call(SYS_ppoll, 0, 0, 0, 0);
#endif
    call(SYS_kill, pid, SIGKILL, 0, 0);
    return unused;
}

JNIEXPORT void JNICALL Java_mailbox_app_Wipe_wipeAndExit(JNIEnv *env, jobject self) {
    (void)env;
    (void)self;
    // 새 스레드의 스택에는 아직 아무것도 없으므로 그 스택은 남겨 두어도 된다.
    pthread_t thread;
    if (pthread_create(&thread, NULL, wipe, NULL) == 0) pthread_join(thread, NULL);
}
