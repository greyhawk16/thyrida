// 커널이 앱의 페이지를 옮기고 버린 옛 자리를, 잠글 때의 마지막 덮기(wipe.c의 flush_free)가 얼마나 지우는지 잰다.
// 진짜 앱에서는 버려진 자리에 비밀이 든 일이 드물어 방법을 견줄 수 없다. 여기서는 페이지마다 표식을 적어 두고 일부러 옮기게 한다.
// `flush-lab.sh`가 에뮬레이터에서 root로 부른다. 인자: 방법, 표식(16글자), 쓸 MB, 옮긴 뒤 기다릴 초.
//   none 덮지 않는다, now 지금의 flush_free, twice 두 번, huge 2MB짜리 큰 페이지부터 받고 flush_free, hugeonly 큰 페이지만
//   mix flush_free를 하고, 받은 것을 한 장 걸러 돌려준 뒤 큰 페이지로 받기를 되풀이한다.
// `hold MB`로 부르면 빈 메모리가 그만큼 남을 때까지 쥐고 있는다. `fill 표식 MB`로 부르면 빈 메모리를 그만큼 표식으로 채우고 지우지 않은 채 죽는다. 그 뒤에 덮으면 덮기가 빈 메모리의
// 어느 만큼에 닿지 못했는지가 회차마다 나온다. 진짜로 새는 일은 드물어서 샌 횟수로는 방법을 견줄 수 없다.
#include "../../main/jni/wipe.c"

#include <stdio.h>

#define HUGE (2L << 20)

static uint64_t lab_pages[1 << 18];

static void die(const char *what) {
    perror(what);
    exit(1);
}

static void write_file(const char *path, const char *text) {
    const int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0 || write(fd, text, strlen(text)) != (ssize_t)strlen(text)) die(path);
    close(fd);
}

static void read_pages(int fd, uintptr_t at, size_t count, size_t page, uint64_t *to) {
    if (pread(fd, to, count * 8, (off_t)(at / page * 8)) != (ssize_t)(count * 8)) die("pagemap");
}

// 큰 페이지로 받은 것과 받지 못해 작은 페이지로 채워진 것을 나누어 센다.
static long huge_kb(void) {
    char text[4096];
    const int fd = open("/proc/self/smaps_rollup", O_RDONLY | O_CLOEXEC);
    const long n = fd < 0 ? 0 : read(fd, text, sizeof(text) - 1);
    if (fd >= 0) close(fd);
    text[n > 0 ? n : 0] = 0;
    const char *found = strstr(text, "AnonHugePages:");
    return found == NULL ? -1 : atol(found + 14);
}

static void take_huge(long end, size_t size) {
    uintptr_t at = (uintptr_t)map_new(size, PROT_READ | PROT_WRITE, MAP_NORESERVE);
    if (at == 0) die("huge");
    const uintptr_t last = at + size;
    at = (at + HUGE - 1) & ~(uintptr_t)(HUGE - 1);
    if (madvise((void *)at, last - at, MADV_HUGEPAGE) != 0) die("MADV_HUGEPAGE");
    // 구역에 남겨 두는 양까지 가면 큰 덩어리는 더 나오지 않고 작은 페이지로 채워진다.
    int small = 0;
    long before = huge_kb();
    for (; at + HUGE <= last && small < 8 && now_ms() < end; at += HUGE) {
        *(volatile char *)at = 0;
        const long after = huge_kb();
        small = after > before ? 0 : small + 1;
        before = after;
    }
}

// 받은 것을 한 장 걸러 돌려준다. 이웃이 남아 있어 큰 덩어리로 합쳐지지 않으므로, 이어서 큰 페이지를 받으면 우리 것이 아니라
// 받지 못하고 남아 있던 큰 덩어리가 나온다.
static void drop_scattered(long kb) {
    const int taken = state.taken < MAX_CHUNKS ? state.taken : MAX_CHUNKS;
    for (; kb > 0 && state.dropped < taken; kb -= FLUSH_CHUNK >> 11, state.dropped++) {
        for (long at = 0; at < FLUSH_CHUNK; at += 2 * (long)state.page) {
            call(SYS_madvise, state.chunks[state.dropped] + at, (long)state.page, MADV_DONTNEED, 0);
        }
    }
}

static void flush_mix(void) {
    flush_free();
    for (int i = 0; i < SWAPS && now_ms() < state.end; i++) {
        drop_scattered(SWAP_KB);
        take_huge(state.end, (size_t)SWAP_KB << 11);
        take_own();
        take_pages(FLUSH_EXTRA_KB);
    }
}

// 표식 한 줄은 32바이트다. 페이지의 첫 줄만 HEAD라서 페이지마다 한 번 센다.
static void mark_page(char *p, const char *mark, size_t page, size_t i) {
    for (size_t at = 0; at < page; at += 32) {
        memcpy(p + at, mark, 16);
        snprintf(p + at + 16, 16, "%s%08zx", at == 0 ? "HEAD" : "BODY", i);
    }
}

static int fill(const char *mark, size_t mb) {
    const size_t page = (size_t)sysconf(_SC_PAGESIZE), n = mb * (1 << 20) / page;
    write_file("/proc/self/oom_score_adj", "-1000");
    char *text = mmap(NULL, n * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (text == MAP_FAILED) die("mmap");
    madvise(text, n * page, MADV_NOHUGEPAGE);
    for (size_t i = 0; i < n; i++) mark_page(text + i * page, mark, page, i);
    printf("filled %zu free %ld\n", n, free_kb());
    fflush(stdout);
    kill(getpid(), SIGKILL);
    return 1;
}

// 빈 메모리가 [leave] MB만 남을 때까지 받아 쥐고 있는다. 진짜 앱이 잠글 때는 빈 메모리가 적고 파일 캐시가 많다.
static int hold(long leave) {
    const size_t page = (size_t)sysconf(_SC_PAGESIZE), chunk = 4 << 20;
    write_file("/proc/self/oom_score_adj", "-1000");
    long held = 0;
    // 0이 아닌 값을 적는다. 커널이 비슷한 페이지를 합치거나 줄이지 못하게 자리마다 다르다.
    while (free_kb() > leave * 1024 + 4096) {
        char *p = mmap(NULL, chunk, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) die("mmap");
        madvise(p, chunk, MADV_NOHUGEPAGE);
        for (size_t at = 0; at < chunk; at += page) *(uintptr_t *)(p + at) = (uintptr_t)(p + at);
        held += (long)(chunk >> 20);
    }
    printf("holding %ld free %ld pid %d\n", held, free_kb(), getpid());
    fflush(stdout);
    for (;;) sleep(60);
}

int main(int count, char **args) {
    if (count == 3 && strcmp(args[1], "hold") == 0) return hold(atol(args[2]));
    if (count == 4 && strcmp(args[1], "fill") == 0 && strlen(args[2]) == 16) return fill(args[2], (size_t)atol(args[3]));
    if (count != 5 || strlen(args[2]) != 16) return 2;
    const char *way = args[1];
    const size_t page = (size_t)sysconf(_SC_PAGESIZE), n = (size_t)atol(args[3]) * (1 << 20) / page;
    if (n > sizeof(lab_pages) / 8 / 2) return 2;
    uint64_t *before = lab_pages, *after = lab_pages + n;
    char *text = mmap(NULL, n * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (text == MAP_FAILED) die("mmap");
    madvise(text, n * page, MADV_NOHUGEPAGE);
    // 이 프로그램의 메모리에 온전한 표식이 따로 남지 않게 페이지에 바로 적는다.
    for (size_t i = 0; i < n; i++) mark_page(text + i * page, args[2], page, i);
    // 이가 빠진 자리를 만들어 커널이 옮길 거리를 준다. 돌려주기 전에 지우는 것은 guard.c와 같다.
    for (size_t i = 0; i < n; i++) {
        if ((i * 2654435761u >> 7) % 3 != 0) continue;
        zero((uintptr_t)text + i * page, page);
        madvise(text + i * page, page, MADV_DONTNEED);
    }
    const int pagemap = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    read_pages(pagemap, (uintptr_t)text, n, page, before);
    write_file("/proc/sys/vm/compact_memory", "1");
    read_pages(pagemap, (uintptr_t)text, n, page, after);
    const uint64_t number = (1ULL << 55) - 1;
    size_t held = 0, moved = 0;
    for (size_t i = 0; i < n; i++) {
        if (before[i] >> 63 == 0) continue;
        held++;
        if ((before[i] & number) != (after[i] & number)) moved++;
    }
    // 앱처럼 죽을 수 있는 자리에서, root가 아닌 채로 받는다.
    write_file("/proc/self/oom_score_adj", "0");
    if (setgid(2000) != 0 || setuid(2000) != 0) die("setuid");
    printf("held %zu moved %zu free %ld\n", held, moved, free_kb());
    fflush(stdout);
    sleep((unsigned)atol(args[4]));

    // 앱이 자기 메모리를 지우고 돌려주는 것과 같다. 남는 것은 커널이 옮기고 버린 자리뿐이다.
    zero((uintptr_t)text, n * page);
    madvise(text, n * page, MADV_DONTNEED);
    // 인자에 있는 표식.
    memset(args[2], 0, 16);
    state.page = page;
    const long cpus = sysconf(_SC_NPROCESSORS_CONF);
    start_helpers(cpus > MAX_HELPERS ? MAX_HELPERS : cpus);
    const long began = now_ms(), free_before = free_kb();
    if (strncmp(way, "huge", 4) == 0) take_huge(now_ms() + FLUSH_SECONDS * 1000L, 4UL << 30);
    const long huge = huge_kb(), huge_ms = now_ms() - began;
    if (strcmp(way, "mix") == 0) flush_mix();
    else if (strcmp(way, "none") != 0 && strcmp(way, "hugeonly") != 0) flush_free();
    if (strcmp(way, "twice") == 0) {
        // 받은 것을 다 돌려주고 처음부터 다시 받는다.
        drop_tables();
        drop_pages(1L << 40);
        state.taken = state.dropped = 0;
        flush_free();
    }
    printf("way %s ms %ld free_before %ld free_after %ld huge_kb %ld huge_ms %ld\n", way, now_ms() - began, free_before, free_kb(), huge, huge_ms);
    fflush(stdout);
    kill(getpid(), SIGKILL);
}
