package mailbox.app

/** 앱의 메모리를 0으로 덮어쓰고 프로세스를 끝낸다. 방법은 `wipe.c`에 있다. */
object Wipe {
    init {
        System.loadLibrary("wipe")
    }

    /** GC가 시스템에 돌려주는 메모리를 먼저 지우게 한다. 바꾼 곳의 수를 돌려준다. 방법은 `guard.c`에 있다. */
    external fun guard(): Int

    /** 돌아오지 않는다. 돌아왔으면 덮어쓰지 못한 것이므로 부른 쪽이 직접 끝내야 한다. */
    external fun wipeAndExit()
}
