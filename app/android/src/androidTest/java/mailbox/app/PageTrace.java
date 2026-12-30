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
 * 스크립트가 `debug.mailbox.forensic`을 1로 바꾸면 그때부터는 앱이 놓은 페이지가 잠그는 동안 어디에 있는지만 쉬지 않고 본다.
 * `R 시각 빈메모리KB 앱메모리KB`가 한 번 본 것이고, `= 물리 상태`는 상태가 바뀐 페이지다. 프로세스가 끝난 뒤에 한꺼번에 적는다.
 * 돌면서 메모리를 새로 받으면 재려는 것이 달라지므로 표는 처음에 한 번만 만든다. 코틀린 라이브러리 없이 돌아야 해서 자바로 쓴다.
 */
public final class PageTrace {
    private static final int PAGE = 4096;
    private static final long PRESENT = 1L << 63;
    private static final long SHARED = 1L << 61;
    private static final long NUMBER = (1L << 55) - 1;
    /** 한 번에 이만큼(240 MB) 늘면 대화하느라 는 것이 아니다. */
    private static final long JUMP = 60_000;
    private static final int LOG = 24 << 20;
    private static final int CHUNK = 1 << 20;
    private static java.lang.reflect.Method property;

    private static boolean signalled() {
        try {
            if (property == null) property = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
            return "1".equals(property.invoke(null, "debug.mailbox.forensic"));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 페이지의 상태 하나. B 빈 목록, T 페이지 표, S 커널이 쓰는 slab, A 프로세스의 메모리, F 파일 캐시, U 그 밖에 표시가 있는 것,
     * 0은 아무 표시도 없는 것으로 CPU가 따로 쥔 빈 페이지나 커널이 바로 쓰는 페이지다.
     */
    private static byte kind(long flags) {
        if ((flags >> 10 & 1) != 0) return 'B';
        if ((flags >> 26 & 1) != 0) return 'T';
        if ((flags >> 7 & 1) != 0) return 'S';
        if ((flags >> 12 & 1) != 0) return 'A';
        if ((flags >> 5 & 1) != 0 || (flags >> 11 & 1) != 0) return 'F';
        // 32번부터는 커널 안의 표시라 상태를 정하는 데 쓰지 않는다.
        return (byte) ((flags & 0xffff_ffffL) == 0 ? '0' : 'U');
    }

    private static long number(byte[] text, int size, String name) {
        int at = new String(text, 0, size, java.nio.charset.StandardCharsets.US_ASCII).indexOf(name);
        if (at < 0) return -1;
        long n = 0;
        for (int i = at + name.length(); i < size && text[i] != '\n'; i++) if (text[i] >= '0' && text[i] <= '9') n = n * 10 + text[i] - '0';
        return n;
    }

    /** 앱이 놓은 페이지는 owner가 있고 seen이 0이다. 지금 쥐고 있는 것은 wipe.c가 직접 지우므로 보지 않는다. */
    private static void follow(String proc, int end, long[] owner, int[] seen, byte[] state, byte[] log, PrintStream out)
            throws IOException, InterruptedException {
        byte[] flags = new byte[CHUNK];
        byte[] text = new byte[4096];
        int used = 0;
        int after = 0;
        try (RandomAccessFile table = new RandomAccessFile("/proc/kpageflags", "r");
             RandomAccessFile memory = new RandomAccessFile("/proc/meminfo", "r")) {
            while (after < 3 && used < LOG - 64) {
                boolean alive = new java.io.File(proc).exists();
                if (!alive) after++;
                memory.seek(0);
                long free = number(text, Math.max(0, memory.read(text)), "MemFree:");
                long held = -1;
                if (alive) {
                    try (RandomAccessFile status = new RandomAccessFile(proc + "/status", "r")) {
                        held = number(text, Math.max(0, status.read(text)), "VmRSS:");
                    } catch (IOException gone) {
                        // 읽는 사이에 끝났다.
                    }
                }
                byte[] line = ("R " + android.os.SystemClock.uptimeMillis() + " " + free + " " + held + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                System.arraycopy(line, 0, log, used, line.length);
                used += line.length;
                for (int first = 0; first < end; first += CHUNK / 8) {
                    int count = Math.min(CHUNK / 8, end - first);
                    boolean read = false;
                    for (int i = 0; i < count; i++) {
                        int p = first + i;
                        if (owner[p] == 0 || seen[p] != 0) continue;
                        if (!read) {
                            table.seek(first * 8L);
                            table.readFully(flags, 0, count * 8);
                            read = true;
                        }
                        long f = 0;
                        for (int b = 7; b >= 0; b--) f = f << 8 | flags[i * 8 + b] & 255;
                        byte now = kind(f);
                        if (now == state[p]) continue;
                        state[p] = now;
                        if (used > LOG - 64) break;
                        // "= 물리 상태"를 문자열을 만들지 않고 적는다.
                        log[used++] = '=';
                        log[used++] = ' ';
                        for (int shift = 28; shift >= 0; shift -= 4) log[used++] = (byte) "0123456789abcdef".charAt(p >> shift & 15);
                        log[used++] = ' ';
                        log[used++] = now;
                        log[used++] = '\n';
                    }
                }
            }
        }
        out.write(log, 0, used);
        out.println((used > LOG - 64 ? "FULL " : "END ") + android.os.SystemClock.uptimeMillis());
        out.flush();
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        String proc = "/proc/" + args[0];
        long interval = Long.parseLong(args[1]);
        int end = Integer.decode(args[2]);
        long[] owner = new long[end];
        int[] seen = new int[end];
        byte[] entries = new byte[1 << 15];
        PrintStream out = new PrintStream(System.out, false);
        long before = 0;
        byte[] state = new byte[end];
        byte[] log = new byte[LOG];
        java.util.Arrays.fill(log, (byte) 1); // 잠그는 동안 새 페이지를 받지 않게 미리 받아 둔다.
        try (RandomAccessFile table = new RandomAccessFile(proc + "/pagemap", "r")) {
            for (int round = 1;; round++) {
                if (signalled()) {
                    out.flush();
                    follow(proc, end, owner, seen, state, log, out);
                    return;
                }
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
                for (long left = interval; left > 0 && !signalled(); left -= 20) Thread.sleep(20);
            }
        }
        out.println("END " + android.os.SystemClock.uptimeMillis());
        out.flush();
    }
}
