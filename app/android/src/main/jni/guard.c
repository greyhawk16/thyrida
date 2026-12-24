// ART가 메모리를 시스템에 돌려주기 직전에 0으로 덮어쓴다.
//
// GC는 살아 있는 객체를 새 자리로 옮기고 옛 자리를 통째로 돌려준다. 커널은 그 페이지를 다시 내줄 때에야 지우므로
// 대화와 열쇠가 빈 메모리에 남고, 잠글 때는 이미 이 앱의 것이 아니라서 찾아 지울 수 없다.
//
// 끝난 스레드의 스택도 그렇다. 암호 함수가 쓰던 열쇠가 스택에 남는데, libc는 스택을 지우지 않고 돌려준다.
//
// ART가 부르는 madvise, munmap, mremap, pthread_create의 주소를 이 파일의 함수로 바꾼다. ART의 모양이 달라 바꿀 곳이 없으면 그대로 둔다.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <malloc.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>

#include "registers.h"

#define BATCH 512
#define ZEROS (64 << 10)
// 스택을 지우는 동안 그 스택에서 도는 함수가 쓰는 크기보다 커야 한다.
#define STACK_IN_USE (32 << 10)
// 마지막 시스템 호출이 돌아올 주소를 둘 자리.
#define STACK_KEEP 256

static int pagemap = -1;
static int memory = -1;
static size_t page;
static const char zeros[ZEROS];

// 돌려줄 구역은 쓰기를 막아 두었을 수 있다. 직접 쓰면 죽으므로 커널에 시킨다. /proc/self/mem은 막아 둔 곳에도 쓴다.
static void zero_run(uintptr_t at, size_t size) {
    while (size > 0) {
        const size_t n = size < ZEROS ? size : ZEROS;
        const struct iovec from = {(void *)zeros, n}, to = {(void *)at, n};
        if (process_vm_writev(getpid(), &from, 1, &to, 1, 0) != (ssize_t)n && pwrite(memory, zeros, n, (off_t)at) != (ssize_t)n) return;
        at += n;
        size -= n;
    }
}

// 메모리에 있거나(63번) 스왑에 있거나 커널이 옮기는 중이고(62번), 파일의 것이 아닌(61번) 페이지만 덮어쓴다.
static void zero_present(uintptr_t at, size_t size) {
    const int error = errno;
    uint64_t entries[BATCH];
    for (size_t left = (size + page - 1) / page; left > 0;) {
        const size_t n = left < BATCH ? left : BATCH;
        if (pread(pagemap, entries, n * 8, (off_t)(at / page * 8)) != (ssize_t)(n * 8)) break;
        for (size_t i = 0; i < n;) {
            size_t end = i;
            while (end < n && entries[end] >> 62 != 0 && !(entries[end] >> 61 & 1)) end++;
            if (end > i) zero_run(at + i * page, (end - i) * page);
            i = end + 1;
        }
        at += n * page;
        left -= n;
    }
    errno = error;
}

static int guarded_madvise(void *at, size_t size, int advice) {
    if (advice == MADV_DONTNEED || advice == MADV_FREE) zero_present((uintptr_t)at, size);
    return madvise(at, size, advice);
}

static int guarded_munmap(void *at, size_t size) {
    zero_present((uintptr_t)at, size);
    return munmap(at, size);
}

// 안드로이드 17의 GC는 힙을 옮길 자리에 mremap으로 덮는다. 거기 남아 있던 페이지는 madvise를 거치지 않고 버려진다.
static void *guarded_mremap(void *at, size_t size, size_t new_size, int flags, void *to) {
    if (flags & MREMAP_FIXED) zero_present((uintptr_t)to, new_size);
    if (new_size < size) zero_present((uintptr_t)at + new_size, size - new_size);
    return mremap(at, size, new_size, flags, to);
}

struct start { void *(*run)(void *); void *arg; };

// 이 스레드가 쓰고 난 스택을 지운다. 지금 쓰는 자리보다 아래만 지우므로 돌아가는 데에는 지장이 없다. 스택의 끝을 돌려준다.
static __attribute__((noinline)) uintptr_t zero_stack(void) {
    pthread_attr_t attr;
    void *base = NULL;
    size_t size = 0;
    if (pthread_getattr_np(pthread_self(), &attr) != 0) return UINTPTR_MAX;
    pthread_attr_getstack(&attr, &base, &size);
    pthread_attr_destroy(&attr);
    const uintptr_t from = (uintptr_t)base, here = (uintptr_t)__builtin_frame_address(0);
    if (from == 0 || here <= from || here - from > size) return UINTPTR_MAX;
    const uintptr_t deep = here - from > STACK_IN_USE ? (here - STACK_IN_USE) / page * page : from;
    if (deep > from) zero_present(from, deep - from);
    return from;
}

static void *run_and_zero(void *given) {
    const struct start start = *(struct start *)given;
    free(given);
    void *result = start.run(start.arg);
    zero_vectors();
    const uintptr_t from = zero_stack();
    // 위에서 지우지 못한 얕은 자리. 지우는 함수의 스택도 여기에 있으므로 시스템 호출 하나로 끝낸다.
    const uintptr_t to = (uintptr_t)__builtin_alloca(STACK_KEEP) - STACK_KEEP;
    if (to <= from) return result;
    const size_t n = to - from < STACK_IN_USE + page ? to - from : STACK_IN_USE + page;
    const struct iovec zero = {(void *)zeros, n}, shallow = {(void *)(to - n), n};
    syscall(SYS_process_vm_writev, getpid(), &zero, 1L, &shallow, 1L, 0L);
    return result;
}

static int guarded_pthread_create(pthread_t *thread, const pthread_attr_t *attr, void *(*run)(void *), void *arg) {
    struct start *start = malloc(sizeof(*start));
    if (start == NULL) return pthread_create(thread, attr, run, arg);
    *start = (struct start){run, arg};
    const int result = pthread_create(thread, attr, run_and_zero, start);
    if (result != 0) free(start);
    return result;
}

static void *replacement(const char *name) {
    if (strcmp(name, "madvise") == 0) return (void *)guarded_madvise;
    if (strcmp(name, "munmap") == 0) return (void *)guarded_munmap;
    if (strcmp(name, "mremap") == 0) return (void *)guarded_mremap;
    if (strcmp(name, "pthread_create") == 0) return (void *)guarded_pthread_create;
    return NULL;
}

static int ends(const char *s, const char *tail) {
    const size_t n = strlen(s), m = strlen(tail);
    return n >= m && strcmp(s + n - m, tail) == 0;
}

static int patch(struct dl_phdr_info *lib, size_t size, void *count) {
    (void)size;
    if (lib->dlpi_name == NULL || !(ends(lib->dlpi_name, "/libart.so") || ends(lib->dlpi_name, "/libartbase.so"))) return 0;
    const ElfW(Dyn) *dynamic = NULL;
    for (int i = 0; i < lib->dlpi_phnum; i++) {
        if (lib->dlpi_phdr[i].p_type == PT_DYNAMIC) dynamic = (const ElfW(Dyn) *)(lib->dlpi_addr + lib->dlpi_phdr[i].p_vaddr);
    }
    if (dynamic == NULL) return 0;
    uintptr_t symbols = 0, names = 0, relocations = 0;
    size_t bytes = 0;
    for (const ElfW(Dyn) *d = dynamic; d->d_tag != DT_NULL; d++) {
        if (d->d_tag == DT_SYMTAB) symbols = d->d_un.d_ptr;
        if (d->d_tag == DT_STRTAB) names = d->d_un.d_ptr;
        if (d->d_tag == DT_JMPREL) relocations = d->d_un.d_ptr;
        if (d->d_tag == DT_PLTRELSZ) bytes = d->d_un.d_val;
    }
    if (symbols == 0 || names == 0 || relocations == 0) return 0;
    // bionic은 파일에 적힌 값을, glibc는 이미 주소로 바꾼 값을 준다.
    const uintptr_t base = lib->dlpi_addr;
    if (symbols < base) symbols += base;
    if (names < base) names += base;
    if (relocations < base) relocations += base;

    for (size_t i = 0; i < bytes / sizeof(ElfW(Rela)); i++) {
        const ElfW(Rela) *r = (const ElfW(Rela) *)relocations + i;
        const char *name = (const char *)names + ((const ElfW(Sym) *)symbols)[ELF64_R_SYM(r->r_info)].st_name;
        void *with = replacement(name);
        if (with == NULL) continue;
        void **slot = (void **)(base + r->r_offset);
        void *around = (void *)((uintptr_t)slot / page * page);
        if (mprotect(around, page, PROT_READ | PROT_WRITE) != 0) continue;
        __atomic_store_n(slot, with, __ATOMIC_SEQ_CST);
        mprotect(around, page, PROT_READ);
        ++*(int *)count;
    }
    return 0;
}

/** 바꾼 곳의 수. 0이면 이 폰의 ART에는 쓸 수 없는 것이다. */
JNIEXPORT jint JNICALL Java_mailbox_app_Wipe_guard(JNIEnv *env, jobject self) {
    (void)env;
    (void)self;
    page = (size_t)sysconf(_SC_PAGESIZE);
    // 디버깅할 수 없는 앱에서는 이 두 파일의 주인이 root라 열 수 없다. 비밀이 생기기 전에 잠깐 풀고 열어 둔다.
    const int before = prctl(PR_GET_DUMPABLE, 0, 0, 0, 0);
    prctl(PR_SET_DUMPABLE, 1, 0, 0, 0);
    pagemap = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    memory = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
    prctl(PR_SET_DUMPABLE, before == 1, 0, 0, 0);
#ifdef M_DECAY_TIME
    // malloc이 돌려주는 것은 가로챌 수 없으므로 돌려주지 않게 한다. Android 15부터 된다.
    mallopt(M_DECAY_TIME, -1);
#endif
    int count = 0;
    if (pagemap >= 0) dl_iterate_phdr(patch, &count);
    return count;
}
