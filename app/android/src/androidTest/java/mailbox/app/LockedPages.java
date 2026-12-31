package mailbox.app;

import java.io.FileWriter;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;

/**
 * mlock으로 고정한 페이지를 커널이 옮기는지 본다. root로 `app_process`를 써서 부른다. 고정한 것과 고정하지 않은 것을
 * 32 MB씩 받아 두고, 메모리를 억지로 모으게 한 뒤 물리 번호가 바뀐 페이지를 센다.
 */
public final class LockedPages {
    private static final int PAGE = 4096;
    private static final int PAGES = 8192;

    public static void main(String[] args) throws Exception {
        long[] at = {map(), map()};
        Class<?> os = Class.forName("android.system.Os");
        Method lock = os.getMethod("mlock", long.class, long.class);
        lock.invoke(null, at[0], (long) PAGES * PAGE);
        long[][] before = {numbers(at[0]), numbers(at[1])};
        for (int round = 1; round <= 5; round++) {
            try (FileWriter compact = new FileWriter("/proc/sys/vm/compact_memory")) {
                compact.write("1");
            }
            Thread.sleep(1_000);
            System.out.println("round " + round + " locked moved " + moved(before[0], numbers(at[0])) + " unlocked moved " + moved(before[1], numbers(at[1])) + " of " + PAGES);
        }
    }

    private static long map() throws Exception {
        Class<?> os = Class.forName("android.system.Os");
        Method mmap = os.getMethod("mmap", long.class, long.class, int.class, int.class, java.io.FileDescriptor.class, long.class);
        // PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS
        long at = (Long) mmap.invoke(null, 0L, (long) PAGES * PAGE, 3, 0x22, new java.io.FileDescriptor(), 0L);
        Class<?> memory = Class.forName("libcore.io.Memory");
        Method poke = memory.getMethod("pokeByte", long.class, byte.class);
        for (int i = 0; i < PAGES; i++) poke.invoke(null, at + (long) i * PAGE, (byte) 1);
        return at;
    }

    private static long[] numbers(long at) throws IOException {
        long[] found = new long[PAGES];
        byte[] entries = new byte[PAGES * 8];
        try (RandomAccessFile table = new RandomAccessFile("/proc/self/pagemap", "r")) {
            table.seek(at / PAGE * 8);
            table.readFully(entries);
        }
        for (int i = 0; i < PAGES; i++) {
            for (int b = 6; b >= 0; b--) found[i] = found[i] << 8 | entries[i * 8 + b] & 255;
            found[i] &= (1L << 55) - 1;
        }
        return found;
    }

    private static int moved(long[] before, long[] now) {
        int count = 0;
        for (int i = 0; i < PAGES; i++) if (before[i] != now[i]) count++;
        return count;
    }
}
