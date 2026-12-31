// 잠글 때 이 프로세스의 메모리를 0으로 덮어쓰고 끝낸다.
//
// 리눅스는 끝난 프로세스의 메모리를 다른 곳에 내줄 때에야 지운다. 그냥 끝내면 대화와 열쇠가
// 빈 메모리에 남고, 바로 메모리를 뜨면 나온다. JVM 안에서는 이미 복사된 문자열을 지울 수 없다.
//
// 1. 다른 스레드를 신호 처리기 안에 세우고 레지스터를 비운다. 덮어쓴 메모리를 건드려 죽는 스레드도 같은 곳에 세운다.
// 2. 구역마다 실제로 쓰인 페이지만 덮어쓴다. 예약만 한 구역까지 쓰면 메모리가 모자란다.
// 3. 빈 메모리를 받아 지운다. GC와 malloc이 잠그기 전에 돌려준 페이지에도 대화와 열쇠가 있는데,
//    그 페이지는 이미 이 앱의 것이 아니라서 2로는 지울 수 없다. 커널은 페이지를 내줄 때 0으로 채운다.
//    GC가 돌려주는 것은 guard.c가 먼저 지운다. 커널이 페이지를 옮기고 남긴 옛 자리는 여기서만 지울 수 있다.
// 4. SIGKILL로 끝낸다. 도중에 멈추면 알람이 끝낸다.
//
// 3은 줄이는 것이지 없애는 것이 아니다. 커널이 어느 페이지를 내줄지는 앱이 고를 수 없다.
//
// 스레드를 세운 뒤에는 malloc을 부르지 않는다. 선 스레드가 malloc의 잠금을 쥐고 있으면 영영 기다린다.
// 덮어쓰기 시작한 뒤에는 libc의 전역 변수도 0이 되므로 시스템 호출을 직접 부른다.
#define _GNU_SOURCE
#include <fcntl.h>
#include <jni.h>
#include <linux/futex.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#ifdef WIPE_REPORT
#include <stdio.h>
#endif
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include "registers.h"

#define PARK_SIGNAL (SIGRTMAX - 3)
#define LIMIT_SECONDS 5
#define FLUSH_SECONDS 2
#define FLUSH_CHUNK (1L << 20)
// 처음에 비어 있던 것보다 이만큼 더 받는다. 그동안 커널이 캐시를 비워 새로 내놓는 페이지가 섞이기 때문이다.
#define FLUSH_EXTRA_KB (64L << 10)
// 커널이 앱에 내주지 않고 비워 두는 양보다 커야 한다.
#define SWAP_KB (128L << 10)
#define SWAPS 4
// 꼭 하는 바퀴가 끝난 뒤, 빈 메모리를 다시 보기 전에 쉬는 시간.
#define REFILL_PAUSE_MS 50
// 그 뒤의 바퀴에서 이만큼(덩어리 수)은 받아야 받은 것으로 센다.
#define REFILL_LEAST 8
#define MAX_HELPERS 16
#define MAX_CHUNKS 32768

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

static char maps[4 << 20];
static uint64_t pages[4096];
static volatile int parked;
static volatile int started;

struct helper { pid_t tid; uintptr_t stack; };

// 빈 메모리를 받는 동안 쓰는 값.
static struct {
    size_t page;
    long end;
    long budget;
    long chunks[MAX_CHUNKS];
    int taken, dropped;
    long tables;
    size_t next_table;
    struct helper helpers[MAX_HELPERS];
    void (*share)(void);
    int ready, round, busy;
    int only; // 이 번호(1부터)의 스레드만 받는다. 0이면 모두 받는다.
} state;

static void park(int signal) {
    (void)signal;
    __atomic_add_fetch(&parked, 1, __ATOMIC_SEQ_CST);
    // 스택을 쓰지 않고 쉰다. 돌아가면 신호 때문에 스택에 적힌 옛 레지스터가 되살아나므로 돌아가지 않는다.
    // 일반 레지스터도 쉬는 동안 커널의 스택에 적힌다. x18은 Android가 따로 쓰므로 둔다.
#if defined(__aarch64__)
    zero_vectors();
    __asm__ volatile(
        ".irp n, 1,2,3,4,5,6,7,9,10,11,12,13,14,15,16,17,19,20,21,22,23,24,25,26,27,28\n"
        "mov x\\n, #0\n"
        ".endr\n"
        "mov x8, %0\n"
        "1: mov x0, #0\n"
        "svc #0\n"
        "b 1b\n"
        : : "i"(SYS_ppoll));
    __builtin_unreachable();
#else
    for (;;) call(SYS_ppoll, 0, 0, 0, 0);
#endif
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
                for (int i = 0; i < MAX_HELPERS; i++) seen |= state.helpers[i].tid == tid;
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
// 61번은 파일의 페이지라는 표시다. [closed]는 쓰기를 막아 둔 구역이다. 이 앱이 쓴 페이지가 있는 곳만 열어서 지운다.
static void wipe_area(uintptr_t from, uintptr_t to, int pagemap, size_t page, int closed) {
    const size_t batch = sizeof(pages) / sizeof(pages[0]);
    for (uintptr_t at = from; at < to; at += batch * page) {
        const size_t n = (to - at) / page < batch ? (to - at) / page : batch;
        const long got = pagemap < 0 ? -1 : call(SYS_pread64, pagemap, (long)pages, (long)(n * 8), (long)(at / page * 8));
        if (got == (long)(n * 8)) {
            int open = !closed;
            for (size_t i = 0; i < n; i++) {
                if (pages[i] >> 62 == 0 || (closed && (pages[i] >> 61 & 1))) continue;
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
    char text[256];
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

static void sleep_ms(long ms) {
    const struct timespec t = {0, ms * 1000000};
    call(SYS_nanosleep, (long)&t, 0, 0, 0);
}

static long map_new(size_t size, int protection, int flags) {
    const long at = call6(SYS_mmap, 0, (long)size, protection, MAP_PRIVATE | MAP_ANONYMOUS | flags, -1, 0);
    return at < 0 && at > -4096 ? 0 : at;
}

static size_t table_span(void) {
    return state.page * (state.page / 8);
}

// 받은 덩어리는 chunks에 쌓는다.
static int take_chunk(void) {
    const long at = map_new(FLUSH_CHUNK, PROT_READ | PROT_WRITE, MAP_POPULATE);
    if (at == 0) return 0;
    const int i = __atomic_fetch_add(&state.taken, 1, __ATOMIC_RELAXED);
    if (i >= MAX_CHUNKS) return 0;
    state.chunks[i] = at;
    return 1;
}

// 보통 페이지로 받는다.
static void take_page_share(void) {
    while (now_ms() < state.end && __atomic_fetch_sub(&state.budget, FLUSH_CHUNK >> 10, __ATOMIC_RELAXED) > 0) {
        if (!take_chunk()) return;
    }
}

// 이 CPU가 따로 쥔 페이지를 다 받는다. 따로 쥔 것은 빈 메모리로 세지 않으므로, 받은 만큼 빈 메모리가 줄기 시작하면 다 나온 것이다.
static void take_own_share(void) {
    long before = free_kb();
    int dry = 0;
    for (long left = SWAP_KB / state.ready; left > 0 && dry < 2 && now_ms() < state.end; left -= FLUSH_CHUNK >> 10) {
        if (!take_chunk()) return;
        const long after = free_kb();
        dry = before - after >= FLUSH_CHUNK >> 11 ? dry + 1 : 0;
        before = after;
    }
}

// 페이지 표로 받는다. 아무것도 쓰지 않은 구역을 읽으면 커널은 0인 페이지 하나를 함께 쓰고 표만 새로 만든다.
// 표 하나가 맡는 넓이마다 한 번씩 읽는다.
static void take_table_share(void) {
    const size_t span = table_span(), count = (SWAP_KB << 10) / state.page;
    while (now_ms() < state.end) {
        const size_t i = __atomic_fetch_add(&state.next_table, 64, __ATOMIC_RELAXED);
        if (i >= count) return;
        for (size_t k = i; k < i + 64 && k < count; k++) (void)*(volatile const char *)(state.tables + k * span);
    }
}

// CPU마다 하나씩 붙어서 함께 받는다. CPU가 따로 쥐고 있는 페이지는 그 CPU에서만 나오고,
// 혼자 받으면 커널이 캐시를 비워 채우는 속도를 넘지 못해 남겨 둔 페이지까지 가지 못한다.
static void *help(void *number) {
    zero_vectors(); // 새 스레드는 만든 스레드의 레지스터를 물려받는다.
    const uint64_t mask = 1ULL << (long)number;
    call(SYS_sched_setaffinity, 0, sizeof(mask), (long)&mask, 0);
    state.helpers[(long)number] = (struct helper){(pid_t)syscall(SYS_gettid), (uintptr_t)&mask};
    __atomic_add_fetch(&state.ready, 1, __ATOMIC_RELEASE);
    for (int seen = 0;; seen++) {
        while (__atomic_load_n(&state.round, __ATOMIC_ACQUIRE) == seen) call(SYS_futex, (long)&state.round, FUTEX_WAIT_PRIVATE, seen, 0);
        if (state.only == 0 || state.only == (long)number + 1) state.share();
        __atomic_sub_fetch(&state.busy, 1, __ATOMIC_RELEASE);
    }
}

static void start_helpers(long count) {
    int made = 0;
    for (long i = 0; i < count; i++) {
        pthread_t thread;
        if (pthread_create(&thread, NULL, help, (void *)i) == 0) made++;
    }
    while (__atomic_load_n(&state.ready, __ATOMIC_ACQUIRE) < made) sleep_ms(1);
}

static void together(void (*share)(void)) {
    state.share = share;
    state.busy = state.ready;
    __atomic_add_fetch(&state.round, 1, __ATOMIC_RELEASE);
    call(SYS_futex, (long)&state.round, FUTEX_WAKE_PRIVATE, MAX_HELPERS, 0);
    if (state.ready == 0) share();
    while (__atomic_load_n(&state.busy, __ATOMIC_ACQUIRE) > 0) sleep_ms(1);
}

// 구역에 여유가 있을 때만 커널이 CPU가 쥔 것을 내주므로, 다른 CPU가 여유를 먼저 써 버리지 않게 하나씩 한다.
static void take_own(void) {
    for (state.only = MAX_HELPERS; state.only > 0; state.only--) if (state.helpers[state.only - 1].tid != 0) together(take_own_share);
}

static void take_pages(long kb) {
    state.budget = kb;
    together(take_page_share);
}

// 먼저 받은 것부터 돌려준다. 커널이 먼저 내주는 구역의 페이지라, 그 구역에 다시 받을 여유가 생긴다.
static void drop_pages(long kb) {
    const int taken = state.taken < MAX_CHUNKS ? state.taken : MAX_CHUNKS;
    for (; kb > 0 && state.dropped < taken; kb -= FLUSH_CHUNK >> 10) call(SYS_munmap, state.chunks[state.dropped++], FLUSH_CHUNK, 0, 0);
}

static void take_tables(void) {
    const size_t size = table_span() * ((SWAP_KB << 10) / state.page);
    state.tables = map_new(size, PROT_READ, MAP_NORESERVE);
    if (state.tables == 0) return;
    call(SYS_madvise, state.tables, (long)size, MADV_NOHUGEPAGE, 0);
    state.next_table = 0;
    together(take_table_share);
}

// 표는 조금 늦게 돌아온다.
static void drop_tables(void) {
    if (state.tables == 0) return;
    const long before = free_kb();
    call(SYS_munmap, state.tables, (long)(table_span() * ((SWAP_KB << 10) / state.page)), 0, 0);
    state.tables = 0;
    for (int i = 0; i < 30 && free_kb() < before + SWAP_KB / 2; i++) sleep_ms(1);
}

// 바꿔 받기 한 번. 표를 놓고 그만큼 보통 페이지로 받은 다음, 먼저 받은 페이지를 놓고 CPU 몫과 표를 다시 받는다.
static void swap_pages(void) {
    drop_tables();
    take_pages(SWAP_KB + FLUSH_EXTRA_KB);
    drop_pages(SWAP_KB * 2);
    take_own();
    take_tables();
}

// 바꿔 받는 사이에 새로 풀린 빈 메모리를 받는다. 받은 덩어리 수를 돌려준다. 받은 것은 놓지 않는다.
// 빈 메모리가 SWAP_KB 아래면 받지 않는다. 처음에 되풀이해 받을 때와 같은 조건이다.
static int refill(void) {
    const long kb = free_kb();
    if (kb <= SWAP_KB || now_ms() >= state.end) return 0;
    const int before = state.taken;
    take_pages(kb);
    return state.taken - before;
}

#ifdef WIPE_REPORT
// 측정용 빌드만 쓴다. 배포하는 앱에는 들어가지 않는다(NativeFlagsTest).
// 덮기 시작한 뒤에는 libc를 부를 수 없으므로 파일은 그 전에 열어 두고, 숫자는 직접 글자로 바꿔 쓴다.
static struct { int fd; int rounds; long tail_kb; long began; } report = {-1, 0, 0, 0};

static void open_report(void) {
    char name[128] = {0}, path[200];
    const int from = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (from < 0) return;
    const ssize_t n = read(from, name, sizeof(name) - 1);
    close(from);
    if (n <= 0) return;
    snprintf(path, sizeof(path), "/data/data/%s/no_backup/wipe-report", name);
    report.fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
}

static char *put(char *to, const char *label, long value) {
    while (*label != 0) *to++ = *label++;
    char digits[24];
    int n = 0;
    do digits[n++] = (char)('0' + value % 10); while ((value /= 10) > 0);
    while (n > 0) *to++ = digits[--n];
    return to;
}

// 한 줄: 꼬리에서 돈 바퀴 수, 꼬리에서 받은 양, 빈 메모리 받기에 걸린 시간, 덮기 전체에 걸린 시간.
static void write_report(long flush_began) {
    if (report.fd < 0) return;
    char line[160], *to = line;
    const long now = now_ms();
    to = put(to, "rounds=", report.rounds);
    to = put(to, " tail_kb=", report.tail_kb);
    to = put(to, " flush_ms=", now - flush_began);
    to = put(to, " total_ms=", now - report.began);
    *to++ = '\n';
    call(SYS_write, report.fd, (long)line, to - line, 0);
}
#endif

// 비어 있는 메모리를 받는다. 받은 것은 끝날 때 0인 채로 돌아간다. 시간 안에 못 받은 것은 남는다.
//
// 커널은 구역마다 얼마쯤을 비워 두고 앱에는 내주지 않는다. 막 돌아온 페이지부터 다시 내주므로, 받고 돌려주기를
// 되풀이해도 오래전에 버려진 같은 페이지가 끝까지 남는다. 그래서 두 가지로 받는다. 커널은 보통 페이지와 페이지 표를
// 다른 목록에서 꺼낸다. 한쪽을 돌려주고 다른 쪽을 그만큼 받으면, 남아 있던 페이지가 나오고 0인 페이지가 그 자리를 채운다.
static void flush_free(void) {
    state.end = now_ms() + FLUSH_SECONDS * 1000L;
    take_own();
    take_tables();
    // CPU가 따로 쥔 페이지는 빈 메모리로 세지 않으므로(수백 MB일 때도 있다) 한 번에 다 받지 못한다. 충분히 줄 때까지 다시 받는다.
    take_pages(free_kb() + FLUSH_EXTRA_KB);
    for (int i = 0; i < SWAPS && free_kb() > SWAP_KB && now_ms() < state.end; i++) take_pages(free_kb());
    for (int i = 0; i < SWAPS && now_ms() < state.end; i++) {
        swap_pages();
        refill();
    }
    // 잠그는 동안 다른 프로세스나 캐시가 내놓는 메모리는 한꺼번에 오지 않는다. 받은 것이 없는 바퀴가 두 번 이어질 때까지 다시 본다.
    // 여기서는 바꿔 받기를 하지 않는다. 바꿔 받기는 받은 것보다 많이 놓으므로, 하면 스스로 놓은 것을 다시 받느라 끝나지 않는다.
    // 받은 양이 REFILL_LEAST보다 적은 바퀴는 못 받은 것으로 센다. 빈 메모리의 숫자는 늘 조금씩 흔들리므로 숫자가 아니라 받은 양을 본다.
    for (int dry = 0; dry < 2 && now_ms() < state.end;) {
        sleep_ms(REFILL_PAUSE_MS);
        const int got = refill();
        dry = got >= REFILL_LEAST ? 0 : dry + 1;
#ifdef WIPE_REPORT
        report.rounds++;
        report.tail_kb += (long)got * (FLUSH_CHUNK >> 10);
#endif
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
        const uintptr_t mine[] = {(uintptr_t)here, (uintptr_t)maps, (uintptr_t)pages, (uintptr_t)&parked, (uintptr_t)&state, (uintptr_t)(&state + 1) - 1};
        int keep = 0;
        for (int i = 0; i < MAX_HELPERS; i++) keep |= state.helpers[i].stack >= from && state.helpers[i].stack < to;
        for (size_t i = 0; i < sizeof(mine) / sizeof(mine[0]); i++) keep |= mine[i] >= from && mine[i] < to;
#ifdef WIPE_REPORT
        keep |= (uintptr_t)&report >= from && (uintptr_t)&report < to;
#endif
        // 장치나 다른 프로세스와 함께 쓰는 메모리는 건드리지 않는다. ART의 힙은 공유로 잡혀 있어도 이 앱만 쓴다.
        if (starts(name, "/dev/") && !starts(name, "/dev/ashmem")) keep = 1;
        if (mode[3] == 's' && (!contains(name, "dalvik") || contains(name, "zygote") || contains(name, "jit"))) keep = 1;
        if (keep) continue;
        wipe_area(from, to, pagemap, page, closed);
        // 지운 것을 돌려준다. 이 앱의 페이지가 있던 구역에 여유가 생겨야, 커널이 거기 버려 둔 옛 자리도 받을 수 있다.
        if (!closed && mode[3] == 'p' && *name != '/') call(SYS_madvise, (long)from, (long)(to - from), MADV_DONTNEED, 0);
    }
}

static void *wipe(void *unused) {
    zero_vectors();
    char here = 0;
    const size_t page = (size_t)sysconf(_SC_PAGESIZE);
    const pid_t pid = getpid();
    const long configured = sysconf(_SC_NPROCESSORS_CONF);
    const long cpus = configured < 1 ? 1 : configured > MAX_HELPERS ? MAX_HELPERS : configured;

    on_signal(SIGALRM, SIG_DFL);
    alarm(LIMIT_SECONDS);
#ifdef WIPE_REPORT
    report.began = now_ms();
    open_report();
#endif
    const int crashes[] = {SIGSEGV, SIGBUS, SIGILL, SIGTRAP, SIGFPE, SIGABRT, SIGSYS, PARK_SIGNAL};
    for (size_t i = 0; i < sizeof(crashes) / sizeof(crashes[0]); i++) on_signal(crashes[i], park);
    state.page = page;
    start_helpers(cpus);
    park_others();

    // 배포용 앱은 자기 pagemap도 열지 못한다. 곧 끝낼 프로세스이므로 되돌리지 않는다.
    prctl(PR_SET_DUMPABLE, 1, 0, 0, 0);
    const int pagemap = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    const int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    size_t size = 0;
    for (ssize_t n; fd >= 0 && size < sizeof(maps) - 1 && (n = read(fd, maps + size, sizeof(maps) - 1 - size)) > 0;) size += (size_t)n;
    maps[size] = 0;

    // 여기부터 libc를 부르지 않는다. 값이 많은 쓰기 구역을 먼저, 쓰기를 막아 둔 구역을 나중에 지운다.
    wipe_maps(pagemap, page, 0, &here);
    wipe_maps(pagemap, page, 1, &here);

#ifdef WIPE_REPORT
    const long flush_began = now_ms();
#endif
    flush_free();
#ifdef WIPE_REPORT
    write_report(flush_began);
#endif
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
