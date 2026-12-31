package mailbox.app;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * 한 프로세스가 가진 메모리를 모두 표준 출력으로 내보낸다. `forensic-test.sh`가 에뮬레이터에서 root로 `app_process`를 써서 부른다.
 * dd로 영역을 처음부터 읽으면 첫 페이지가 아직 없는 영역을 통째로 빠뜨린다. 그래서 페이지 표를 보고 있는 페이지만 하나씩 읽는다.
 * 읽지 못한 페이지의 수를 표준 오류에 적는다. 0이 아니면 다 본 것이 아니다.
 * 코틀린 라이브러리 없이 돌아야 해서 자바로 쓴다.
 */
public final class MemoryDump {
    private static final int PAGE = 4096;
    /** 페이지 표에서 메모리에 있거나(63) 스왑에 있다(62)는 비트. */
    private static final long HELD = 3L << 62;

    public static void main(String[] args) throws IOException {
        String proc = "/proc/" + args[0];
        List<String> maps = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader(proc + "/maps"))) {
            for (String line = r.readLine(); line != null; line = r.readLine()) maps.add(line);
        }
        long read = 0;
        long failed = 0;
        byte[] page = new byte[PAGE];
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 20);
             RandomAccessFile memory = new RandomAccessFile(proc + "/mem", "r");
             RandomAccessFile table = new RandomAccessFile(proc + "/pagemap", "r")) {
            for (String line : maps) {
                // 커널이 보여 주는 시계 값이라 앱의 것이 아니고 읽을 수도 없다.
                if (line.contains("[vvar") || line.contains("[vsyscall")) continue;
                String[] range = line.substring(0, line.indexOf(' ')).split("-");
                long from = Long.parseUnsignedLong(range[0], 16);
                int pages = (int) ((Long.parseUnsignedLong(range[1], 16) - from) / PAGE);
                byte[] entries = new byte[1 << 15];
                for (int first = 0; first < pages; first += entries.length / 8) {
                    int count = Math.min(entries.length / 8, pages - first);
                    table.seek((from / PAGE + first) * 8);
                    table.readFully(entries, 0, count * 8);
                    for (int i = 0; i < count; i++) {
                        // 맨 위 두 비트는 리틀 엔디언의 마지막 바이트에 있다.
                        if (((long) entries[i * 8 + 7] << 56 & HELD) == 0) continue;
                        try {
                            memory.seek(from + (long) (first + i) * PAGE);
                            memory.readFully(page);
                            out.write(page);
                            read += PAGE;
                        } catch (IOException e) {
                            failed++;
                        }
                    }
                }
            }
        }
        System.err.println("read " + read + " failed " + failed);
    }
}
