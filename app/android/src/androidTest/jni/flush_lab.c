// 커널이 앱의 페이지를 옮기고 버린 옛 자리를, 잠글 때의 마지막 덮기(wipe.c의 flush_free)가 얼마나 지우는지 잰다.
// 진짜 앱에서는 버려진 자리에 비밀이 든 일이 드물어 방법을 견줄 수 없다. 여기서는 페이지마다 표식을 적어 두고 일부러 옮기게 한다.
// `flush-lab.sh`가 에뮬레이터에서 root로 부른다. 인자: 방법, 표식(16글자), 쓸 MB, 옮긴 뒤 기다릴 초.
//   none 덮지 않는다, now 지금의 flush_free, twice 두 번, huge 2MB짜리 큰 페이지부터 받고 flush_free, hugeonly 큰 페이지만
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

static void take_huge(void) {
    const long end = now_ms() + FLUSH_SECONDS * 1000L;
    const size_t size = 4UL << 30;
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

int main(int count, char **args) {
    if (count != 5 || strlen(args[2]) != 16) return 2;
    const char *way = args[1];
    const size_t page = (size_t)sysconf(_SC_PAGESIZE), n = (size_t)atol(args[3]) * (1 << 20) / page;
    if (n > sizeof(lab_pages) / 8 / 2) return 2;
    uint64_t *before = lab_pages, *after = lab_pages + n;
    char *text = mmap(NULL, n * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (text == MAP_FAILED) die("mmap");
    madvise(text, n * page, MADV_NOHUGEPAGE);
    // 이 프로그램의 메모리에 온전한 표식이 따로 남지 않게 페이지에 바로 적는다.
    for (size_t i = 0; i < n; i++) {
        char *p = text + i * page;
        for (size_t at = 0; at < page; at += 32) {
            memcpy(p + at, args[2], 16);
            snprintf(p + at + 16, 16, "%s%08zx", at == 0 ? "HEAD" : "BODY", i);
        }
    }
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
    if (strncmp(way, "huge", 4) == 0) take_huge();
    const long huge = huge_kb(), huge_ms = now_ms() - began;
    if (strcmp(way, "none") != 0 && strcmp(way, "hugeonly") != 0) flush_free();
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
