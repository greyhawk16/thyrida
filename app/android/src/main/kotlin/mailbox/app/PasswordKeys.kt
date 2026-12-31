package mailbox.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 비밀번호 자판을 섞는지. 가입하며 비밀번호를 정하는 화면과 설정에서 바꾼다.
 * 잠금 화면도 따라야 하므로 잠금을 풀기 전에 읽는다([Platform.mixPasswordKeys]).
 */
object PasswordKeys {
    /** 화면에서 읽으면 바꿀 때 다시 그려진다. */
    var mixed by mutableStateOf(true)
        internal set

    /**
     * 비밀번호가 숫자만인지. 그러면 잠금 화면의 자판이 숫자판으로 열린다. 맞는 비밀번호로 열었을 때와 바꾸기가 끝났을 때 적는다.
     * 비밀번호를 바꾸다 끊기면 실제와 어긋날 수 있으므로, 자판에는 판을 바꾸는 글쇠가 늘 있다.
     */
    var digits by mutableStateOf(false)
        internal set

    fun load(platform: Platform) {
        mixed = platform.mixPasswordKeys
        digits = platform.digitPassword
    }

    /** 파일에 적고 다시 읽는다. 저장할 자리가 없어 못 적으면 옛 값 그대로이고 화면도 그것을 보인다. */
    fun setMixed(platform: Platform, on: Boolean) {
        platform.mixPasswordKeys = on
        load(platform)
    }

    fun setDigits(platform: Platform, on: Boolean) {
        if (platform.digitPassword != on) platform.digitPassword = on
        load(platform)
    }
}
