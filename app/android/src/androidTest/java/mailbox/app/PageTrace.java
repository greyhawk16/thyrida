package mailbox.app;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;

/**
 * 앱이 쓰는 물리 페이지가 언제 들어오고 나갔는지 적는다. 잠근 뒤 남은 페이지가 앱의 어느 자리였고 언제 놓였는지 가릴 때 쓴다.
 * root로 `app_process`를 써서 부른다. 인자: 프로세스 번호, 재는 간격(ms), 물리 페이지 번호의 끝.
 * `S 시각`이 한 번 잰 것이고, `+ 물리 가상 구역`은 새로 쓰기 시작한 페이지, `- 물리 가상`은 놓은 페이지다. 번호는 모두 16진수다.
 * 돌면서 메모리를 새로 받으면 재려는 것이 달라지므로 표는 처음에 한 번만 만든다. 코틀린 라이브러리 없이 돌아야 해서 자바로 쓴다.
 */
public final class PageTrace {
    private static final int PAGE = 4096;
    private static final long PRESENT = 1L << 63;
    private static final long SHARED = 1L << 61;
    private static final long NUMBER = (1L << 55) - 1;
    /** 한 번에 이만큼(240 MB) 늘면 대화하느라 는 것이 아니다. */
    private static final long JUMP = 60_000;

    public static void main(String[] args) throws IOException, InterruptedException {
        String proc = "/proc/" + args[0];
        long interval = Long.parseLong(args[1]);
        int end = Integer.decode(args[2]);
        long[] owner = new long[end];
        int[] seen = new int[end];
        byte[] entries = new byte[1 << 15];
        PrintStream out = new PrintStream(System.out, false);
        long before = 0;
        try (RandomAccessFile table = new RandomAccessFile(proc + "/pagemap", "r")) {
            for (int round = 1;; round++) {
                out.println("S " + android.os.SystemClock.uptimeMillis());
                long held = 0;
                try (BufferedReader maps = new BufferedReader(new FileReader(proc + "/maps"))) {
                    for (String line = maps.readLine(); line != null; line = maps.readLine()) {
                        if (line.contains("[v")) continue;
                        int dash = line.indexOf('-');
                        int space = line.indexOf(' ');
                        long from = Long.parseUnsignedLong(line.substring(0, dash), 16) / PAGE;
                        long to = Long.parseUnsignedLong(line.substring(dash + 1, space), 16) / PAGE;
                        boolean heap = line.contains("dalvik");
                        String[] field = line.split(" +", 6);
                        String name = field.length > 5 ? field[5].replace(' ', '_') : "anon";
                        for (long at = from; at < to; at += entries.length / 8) {
                            int count = (int) Math.min(entries.length / 8, to - at);
                            table.seek(at * 8);
                            if (table.read(entries, 0, count * 8) != count * 8) break;
                            for (int i = 0; i < count; i++) {
                                long entry = 0;
                                for (int b = 7; b >= 0; b--) entry = entry << 8 | entries[i * 8 + b] & 255;
                                // 파일의 페이지는 앱의 글이 아니다. ART의 힙은 공유로 잡혀 있어도 이 앱만 쓴다.
                                if ((entry & PRESENT) == 0 || (entry & SHARED) != 0 && !heap) continue;
                                long number = entry & NUMBER;
                                if (number == 0 || number >= end) continue;
                                int p = (int) number;
                                held++;
                                if (seen[p] == 0 || owner[p] != at + i) out.println("+ " + Long.toHexString(p) + " " + Long.toHexString(at + i) + " " + field[1] + " " + name);
                                owner[p] = at + i;
                                seen[p] = round;
                            }
                        }
                        // 잠그면서 빈 메모리를 받기 시작했다. 거기서 받은 페이지는 0이 되므로 더 볼 것이 없다.
                        if (round > 1 && held - before > JUMP) {
                            out.println("FLUSH " + android.os.SystemClock.uptimeMillis());
                            out.flush();
                            return;
                        }
                    }
                } catch (IOException gone) {
                    break;
                }
                if (held == 0) break;
                for (int p = 0; p < end; p++) {
                    if (seen[p] == 0 || seen[p] == round) continue;
                    out.println("- " + Integer.toHexString(p) + " " + Long.toHexString(owner[p]));
                    seen[p] = 0;
                }
                out.flush();
                before = held;
                Thread.sleep(interval);
            }
        }
        out.println("END " + android.os.SystemClock.uptimeMillis());
        out.flush();
    }
}
