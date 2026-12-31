package mailbox.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 표준 입력으로 받은 가짜 글을 페이지마다 하나씩 적고 끝낼 때까지 들고 있는다. `forensic-test.sh`가 root로 `app_process`를 써서 부른다.
 * 살아 있는 것이 덤프에서 나오지 않으면 덤프가 메모리를 놓친 것이고, 죽인 것이 얼마나 나오는지는 놓아준 페이지가 얼마나 남는지를 보여 준다.
 * 글을 인자로 받으면 프로세스 목록과 기록에 남아서 표준 입력으로 받는다. 코틀린 라이브러리 없이 돌아야 해서 자바로 쓴다.
 */
public final class Canary {
    private static final int PAGE = 4096;

    public static void main(String[] args) throws IOException, InterruptedException {
        int pages = Integer.parseInt(args[0]);
        byte[] text = new BufferedReader(new InputStreamReader(System.in)).readLine().getBytes(StandardCharsets.UTF_8);
        ByteBuffer held = ByteBuffer.allocateDirect(pages * PAGE);
        for (int i = 0; i < pages; i++) {
            held.position(i * PAGE);
            held.put(text);
        }
        System.out.println("ready " + android.os.Process.myPid());
        while (held.isDirect()) Thread.sleep(60_000);
    }
}
