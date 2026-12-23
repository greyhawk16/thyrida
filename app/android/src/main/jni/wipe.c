// 잠글 때 이 프로세스의 메모리를 0으로 덮어쓰고 끝낸다.
//
// 리눅스는 끝난 프로세스의 메모리를 다른 곳에 내줄 때에야 지운다. 그냥 끝내면 대화와 열쇠가
// 빈 메모리에 남고, 바로 메모리를 뜨면 나온다. JVM 안에서는 이미 복사된 문자열을 지울 수 없다.
//
// 1. 다른 스레드를 신호 처리기 안에 세운다. 덮어쓴 메모리를 건드려 죽는 스레드도 같은 곳에 세운다.
// 2. 구역마다 실제로 쓰인 페이지만 덮어쓴다. 예약만 한 구역까지 쓰면 메모리가 모자란다.
// 3. 빈 메모리를 받아 지운다. GC와 malloc이 잠그기 전에 돌려준 페이지에도 대화와 열쇠가 있는데,
//    그 페이지는 이미 이 앱의 것이 아니라서 2로는 지울 수 없다. 커널은 페이지를 내줄 때 0으로 채운다.
//    GC가 돌려주는 것은 guard.c가 먼저 지운다. 커널이 페이지를 옮기고 남긴 옛 자리는 여기서만 지울 수 있다.
// 4. 스왑에 있던 것은 버리고, 버린 자리에 남은 압축된 내용까지 밀어내고 덮어쓴다.
// 5. SIGKILL로 끝낸다. 도중에 멈추면 알람이 끝낸다.
//
// 스레드를 세운 뒤에는 malloc을 부르지 않는다. 선 스레드가 malloc의 잠금을 쥐고 있으면 영영 기다린다.
// 덮어쓰기 시작한 뒤에는 libc의 전역 변수도 0이 되므로 시스템 호출을 직접 부른다.
#define _GNU_SOURCE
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
#define LIMIT_SECONDS 7
#define FLUSH_SECONDS 2
#define FLUSH_CHUNK (8L << 20)
// 처음에 비어 있던 것보다 이만큼 더 받는다. 그동안 커널이 캐시를 비워 새로 내놓는 페이지가 섞이기 때문이다.
#define FLUSH_EXTRA_KB (64L << 10)

static long call6(long n, long a, long b, long c, long d, long e, long f) {
#if defined(__aarch64__)
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
    return x0;
#elif defined(__x86_64__)
    register long r10 __asm__("r10") = d;
    register long r8 __asm__("r8") = e;
    register long r9 __asm__("r9") = f;
    long result;
    __asm__ volatile("syscall" : "=a"(result) : "a"(n), "D"(a), "S"(b), "d"(c), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return result;
#else
#error "unsupported architecture"
#endif
}

static long call(long n, long a, long b, long c, long d) {
    return call6(n, a, b, c, d, 0, 0);
}

// 커널이 받는 형식. libc의 sigaction은 ART가 가로채므로 쓰지 않는다.
struct kernel_sigaction {
    void (*handler)(int);
    unsigned long flags;
    void (*restorer)(void);
    uint64_t mask;
};

// 스왑의 빈틈을 메울 때 한 번에 내보내는 크기와, 내보내는 페이지 수의 아래위 한도.
#define FILL_CHUNK (4L << 20)
#define FILL_MIN 4096L
#define FILL_MAX 40960L
#define FILL_MS 1500

static char maps[4 << 20];
static uint64_t pages[4096];
// 스왑에 있어서 버린 페이지 수.
static long dropped;
static volatile int parked;
static volatile int started;

static void park(int signal) {
    (void)signal;
    __atomic_add_fetch(&parked, 1, __ATOMIC_SEQ_CST);
    for (;;) call(SYS_ppoll, 0, 0, 0, 0);
}

static void on_signal(int signal, void (*handler)(int)) {
    struct kernel_sigaction action = {
        // 스레드의 스택 위치까지 망가졌을 수 있으므로 신호용 스택에서 돈다.
        handler, 0x04000000 /* SA_RESTORER */ | 0x08000000 /* SA_ONSTACK */, (void (*)(void))park, ~0ULL,
    };
    call(SYS_rt_sigaction, signal, (long)&action, 0, 8);
}

static void park_others(void) {
    const pid_t me = (pid_t)syscall(SYS_gettid);
    const pid_t pid = getpid();
    static pid_t done[4096];
    static char entries[32768];
    int count = 0;
    const int tasks = open("/proc/self/task", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (tasks < 0) return;
    // 세우는 사이에 새로 생긴 스레드까지 두 번 훑는다.
    for (int pass = 0; pass < 2; pass++) {
        const int before = parked;
        int sent = 0;
        lseek(tasks, 0, SEEK_SET);
        for (long n; (n = syscall(SYS_getdents64, tasks, entries, sizeof(entries))) > 0;) {
            // 항목마다 번호 8, 다음 자리 8, 길이 2, 종류 1바이트 뒤에 이름이 온다.
            for (long at = 0; at < n; at += *(const uint16_t *)(entries + at + 16)) {
                const pid_t tid = atoi(entries + at + 19);
                int seen = tid == 0 || tid == me;
                for (int i = 0; i < count; i++) seen |= done[i] == tid;
                if (seen || count == 4096) continue;
                done[count++] = tid;
                if (syscall(SYS_tgkill, pid, tid, PARK_SIGNAL) == 0) sent++;
            }
        }
        // 신호를 막아 둔 스레드는 기다려도 서지 않는다. 덮어쓴 메모리를 건드리면 그때 선다.
        const struct timespec tick = {0, 1000000};
        for (int i = 0; i < 100 && parked < before + sent; i++) nanosleep(&tick, NULL);
    }
    close(tasks);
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
// 스왑에 있는 것은 덮어쓰려면 메모리로 풀어야 한다. 그 자리를 만드느라 커널이 아직 지우지 않은 페이지를 스왑으로 내보내고
// 원래 자리를 지우지 않은 채 비우므로, 풀지 않고 버린다. 함께 쓰는 구역([shared])은 버려도 남아서 덮어쓴다.
// 61번은 파일의 페이지라는 표시다. [closed]는 쓰기를 막아 둔 구역이다. 이 앱이 쓴 페이지가 있는 곳만 열어서 지운다.
static void wipe_area(uintptr_t from, uintptr_t to, int pagemap, size_t page, int closed, int shared) {
    const size_t batch = sizeof(pages) / sizeof(pages[0]);
    for (uintptr_t at = from; at < to; at += batch * page) {
        const size_t n = (to - at) / page < batch ? (to - at) / page : batch;
        const long got = pagemap < 0 ? -1 : call(SYS_pread64, pagemap, (long)pages, (long)(n * 8), (long)(at / page * 8));
        if (got == (long)(n * 8)) {
            int open = !closed;
            for (size_t i = 0; i < n; i++) {
                if (pages[i] >> 62 == 0 || (closed && (pages[i] >> 61 & 1))) continue;
                if (pages[i] >> 62 == 1 && !shared && call(SYS_madvise, (long)(at + i * page), (long)page, MADV_DONTNEED, 0) == 0) {
                    dropped++;
                    continue;
                }
                if (!open && call(SYS_mprotect, (long)at, (long)(n * page), PROT_READ | PROT_WRITE, 0) != 0) break;
                open = 1;
                zero(at + i * page, page);
            }
        } else if (!closed) {
            unsigned char *in = (unsigned char *)pages;
            if (call(SYS_mincore, (long)at, (long)(n * page), (long)in, 0) != 0) continue;
            for (size_t i = 0; i < n; i++) if (in[i] & 1) zero(at + i * page, page);
        }
    }
}

static long free_kb(void) {
    static char text[512];
    const long fd = call(SYS_openat, AT_FDCWD, (long)"/proc/meminfo", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    const long n = call(SYS_read, fd, (long)text, sizeof(text) - 1, 0);
    call(SYS_close, fd, 0, 0, 0);
    text[n > 0 ? n : 0] = 0;
    for (const char *p = text; *p != 0; p++) {
        if (!starts(p, "MemFree:")) continue;
        long kb = 0;
        for (p += 8; *p == ' '; p++) {}
        for (; *p >= '0' && *p <= '9'; p++) kb = kb * 10 + (*p - '0');
        return kb;
    }
    return 0;
}

static long now_ms(void) {
    struct timespec t = {0, 0};
    call(SYS_clock_gettime, CLOCK_MONOTONIC, (long)&t, 0, 0);
    return t.tv_sec * 1000L + t.tv_nsec / 1000000;
}

// 비어 있는 메모리를 모두 받는다. 조금 남겨 두면 GC가 막 돌려준 페이지가 거기에 남을 수 있다.
// 받은 것은 끝날 때 0인 채로 돌아간다. 시간 안에 못 받은 것은 남는다.
// CPU마다 막 돌아온 페이지를 따로 쥐고 있으므로 CPU를 옮겨 가며 받는다.
static void flush_free(int cpus) {
    const long end = now_ms() + FLUSH_SECONDS * 1000L;
    int cpu = 0;
    for (long left = free_kb() + FLUSH_EXTRA_KB; left > 0 && now_ms() < end; left -= FLUSH_CHUNK >> 10) {
        const uint64_t mask = 1ULL << cpu;
        call(SYS_sched_setaffinity, 0, sizeof(mask), (long)&mask, 0);
        cpu = (cpu + 1) % cpus;
        const long at = call6(SYS_mmap, 0, FLUSH_CHUNK, PROT_READ | PROT_WRITE,
                              MAP_PRIVATE | MAP_ANONYMOUS | MAP_POPULATE, -1, 0);
        if (at < 0 && at > -4096) return;
    }
}

// 압축 스왑은 여러 프로세스의 조각을 한 페이지에 담는다. 버린 조각은 그 자리가 다시 쓰일 때까지 남고,
// 열쇠처럼 압축되지 않는 값은 원래 모양 그대로다. 다른 프로세스의 조각과 섞인 페이지는 빈 메모리로 돌아오지도 않는다.
// 그래서 압축한 크기가 고루 다른 무작위 페이지를 스왑으로 내보내, 크기별로 생긴 빈틈을 덮어쓴다.
static void fill_swap_holes(int pagemap, size_t page) {
    long left = dropped * 2 < FILL_MIN ? FILL_MIN : dropped * 2 > FILL_MAX ? FILL_MAX : dropped * 2;
    const long end = now_ms() + FILL_MS;
    uint64_t random = (uint64_t)now_ms() * 0x9e3779b97f4a7c15ULL | 1;
    for (; left > 0 && now_ms() < end; left -= FILL_CHUNK / (long)page) {
        const long at = call6(SYS_mmap, 0, FILL_CHUNK, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (at < 0 && at > -4096) return;
        for (long p = at; p < at + FILL_CHUNK; p += (long)page) {
            random ^= random << 13, random ^= random >> 7, random ^= random << 17;
            const long words = (long)(random % (page / 8)) + 1;
            for (long i = 0; i < words; i++) {
                random ^= random << 13, random ^= random >> 7, random ^= random << 17;
                ((volatile uint64_t *)p)[i] = random;
            }
        }
        call(SYS_madvise, at, FILL_CHUNK, MADV_PAGEOUT, 0);
        // 스왑이 없으면 메모리만 차지한다.
        uint64_t entry = 0;
        if (call(SYS_pread64, pagemap, (long)&entry, 8, at / (long)page * 8) != 8 || entry >> 62 != 1) {
            call(SYS_munmap, at, FILL_CHUNK, 0, 0);
            return;
        }
    }
}

// 스왑에서 풀려난 자리는 CPU마다 64개까지 모였다가 한꺼번에 비워진다. 그 전에는 압축된 내용이 그대로 남으므로,
// CPU마다 0인 페이지를 스왑으로 내보냈다 버려서 모인 것을 밀어낸다.
static void push_swap_slots(int cpus, size_t page) {
    const long size = (long)(256 * page);
    const long at = call6(SYS_mmap, 0, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (at < 0 && at > -4096) return;
    for (int cpu = 0; cpu < cpus; cpu++) {
        const uint64_t mask = 1ULL << cpu;
        if (call(SYS_sched_setaffinity, 0, sizeof(mask), (long)&mask, 0) != 0) continue;
        zero((uintptr_t)at, (size_t)size);
        call(SYS_madvise, at, size, MADV_PAGEOUT, 0);
        call(SYS_madvise, at, size, MADV_DONTNEED, 0);
    }
}

// maps의 한 줄은 "시작-끝 rw-p 오프셋 장치 번호 이름"이다. [here]는 덮어쓰는 스레드의 스택이다.
static void wipe_maps(int pagemap, size_t page, int closed, const char *here) {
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

        // 쓰기를 막아 둔 구역에도 이 앱이 쓴 페이지가 있을 수 있다. 실행 중인 코드가 든 구역은 그대로 둔다.
        const int writable = mode[0] == 'r' && mode[1] == 'w';
        if (writable == closed) continue;
        if (closed && (mode[2] == 'x' || mode[3] != 'p' || starts(name, "[v"))) continue;
        // 이 함수가 쓰고 있는 스택과 전역 변수. 대화나 열쇠가 들어온 적이 없다.
        const uintptr_t mine[] = {(uintptr_t)here, (uintptr_t)maps, (uintptr_t)pages, (uintptr_t)&parked};
        int keep = 0;
        for (size_t i = 0; i < sizeof(mine) / sizeof(mine[0]); i++) keep |= mine[i] >= from && mine[i] < to;
        // 장치나 다른 프로세스와 함께 쓰는 메모리는 건드리지 않는다. ART의 힙은 공유로 잡혀 있어도 이 앱만 쓴다.
        if (starts(name, "/dev/") && !starts(name, "/dev/ashmem")) keep = 1;
        if (mode[3] == 's' && (!contains(name, "dalvik") || contains(name, "zygote") || contains(name, "jit"))) keep = 1;
        if (keep) continue;
        wipe_area(from, to, pagemap, page, closed, mode[3] == 's');
    }
}

static void *wipe(void *unused) {
    char here = 0;
    const size_t page = (size_t)sysconf(_SC_PAGESIZE);
    const pid_t pid = getpid();
    const long configured = sysconf(_SC_NPROCESSORS_CONF);
    const int cpus = configured < 1 ? 1 : configured > 64 ? 64 : (int)configured;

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

    // 여기부터 libc를 부르지 않는다. 값이 많은 쓰기 구역을 먼저, 쓰기를 막아 둔 구역을 나중에 지운다.
    wipe_maps(pagemap, page, 0, &here);
    wipe_maps(pagemap, page, 1, &here);

    fill_swap_holes(pagemap, page);
    push_swap_slots(cpus, page);
    flush_free(cpus);
#ifdef WIPE_HOLD
    for (;;) call(SYS_ppoll, 0, 0, 0, 0);
#endif
    call(SYS_kill, pid, SIGKILL, 0, 0);
    return unused;
}

JNIEXPORT void JNICALL Java_mailbox_app_Wipe_wipeAndExit(JNIEnv *env, jobject self) {
    (void)env;
    (void)self;
    // 두 곳에서 함께 부르면 서로를 세운다. 나중에 온 쪽은 먼저 온 쪽이 끝내기를 기다린다.
    if (__atomic_exchange_n(&started, 1, __ATOMIC_SEQ_CST)) for (;;) pause();
    // 새 스레드의 스택에는 아직 아무것도 없으므로 그 스택은 남겨 두어도 된다.
    pthread_t thread;
    if (pthread_create(&thread, NULL, wipe, NULL) == 0) pthread_join(thread, NULL);
}
