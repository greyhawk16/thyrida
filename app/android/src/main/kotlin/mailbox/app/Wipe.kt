package mailbox.app

/** 앱의 메모리를 0으로 덮어쓰고 프로세스를 끝낸다. 방법은 `wipe.c`에 있다. */
object Wipe {
    init {
        System.loadLibrary("wipe")
    }

    /** 돌아오지 않는다. 돌아왔으면 덮어쓰지 못한 것이므로 부른 쪽이 직접 끝내야 한다. */
    external fun wipeAndExit()
}
