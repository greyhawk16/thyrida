package mailbox.app;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.util.BitSet;

/**
 * 물리 페이지를 지금 누가 쥐고 있는지 적는다. 앱이 놓았는데 빈 목록에 가지 않은 페이지의 주인을 가릴 때 쓴다.
 * root로 `app_process`를 써서 부른다. 인자: 물리 페이지 번호의 끝. 표준 입력: 볼 번호를 한 줄에 하나씩 16진수로.
 * `P 물리 표시 매핑수 cgroup`은 커널이 적어 둔 값 그대로이고(kpageflags, kpagecount, kpagecgroup, 읽을 수 없으면 -),
 * `M 물리 프로세스 가상 권한 구역`은 그것을 매핑한 곳이다. `N 프로세스 이름`은 다 보지 못한 프로세스다. 코틀린 라이브러리 없이 돌아야 해서 자바로 쓴다.
 */
public final class PageOwners {
    private static final int PAGE = 4096;
    /** 이보다 넓은 구역은 예약만 한 것이라 다 읽으면 끝나지 않는다. 건너뛰면 N으로 적는다. */
    private static final long WIDEST = 1L << 24;

    private static String entry(String file, long page) {
        try (RandomAccessFile table = new RandomAccessFile(file, "r")) {
            table.seek(page * 8);
            return Long.toHexString(Long.reverseBytes(table.readLong()));
        } catch (IOException e) {
            return "-";
        }
    }

    public static void main(String[] args) throws IOException {
        int end = Integer.decode(args[0]);
        BitSet wanted = new BitSet(end);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) wanted.set(Integer.parseInt(line.trim(), 16));
        PrintStream out = new PrintStream(System.out, false);
        out.println("T " + android.os.SystemClock.uptimeMillis());
        for (int p = wanted.nextSetBit(0); p >= 0; p = wanted.nextSetBit(p + 1)) {
            out.println("P " + Integer.toHexString(p) + " " + entry("/proc/kpageflags", p) + " " + entry("/proc/kpagecount", p) + " " + entry("/proc/kpagecgroup", p));
        }
        byte[] entries = new byte[1 << 16];
        for (File proc : new File("/proc").listFiles((dir, name) -> Character.isDigit(name.charAt(0)))) {
            String pid = proc.getName();
            try (BufferedReader maps = new BufferedReader(new FileReader(new File(proc, "maps")));
                 RandomAccessFile table = new RandomAccessFile(new File(proc, "pagemap"), "r")) {
                for (String line = maps.readLine(); line != null; line = maps.readLine()) {
                    if (line.contains("[v")) continue;
                    String[] field = line.split(" +", 6);
                    String name = field.length > 5 ? field[5].replace(' ', '_') : "anon";
                    int dash = field[0].indexOf('-');
                    long from = Long.parseUnsignedLong(field[0].substring(0, dash), 16) / PAGE;
                    long to = Long.parseUnsignedLong(field[0].substring(dash + 1), 16) / PAGE;
                    if (to - from > WIDEST) {
                        out.println("N " + pid + " " + field[0] + " " + name);
                        continue;
                    }
                    for (long at = from; at < to; at += entries.length / 8) {
                        int count = (int) Math.min(entries.length / 8, to - at);
                        table.seek(at * 8);
                        table.readFully(entries, 0, count * 8);
                        for (int i = 0; i < count; i++) {
                            if (entries[i * 8 + 7] >= 0) continue; // 맨 위 비트가 메모리에 있다는 표시다.
                            long e = 0;
                            for (int b = 7; b >= 0; b--) e = e << 8 | entries[i * 8 + b] & 255;
                            long p = e & ((1L << 55) - 1);
                            if (p == 0 || p >= end || !wanted.get((int) p)) continue;
                            out.println("M " + Long.toHexString(p) + " " + pid + " " + Long.toHexString(at + i) + " " + field[1] + " " + name);
                        }
                    }
                }
            } catch (IOException e) {
                out.println("N " + pid + " " + e.getMessage());
            }
        }
        out.println("END " + android.os.SystemClock.uptimeMillis());
        out.flush();
    }
}
