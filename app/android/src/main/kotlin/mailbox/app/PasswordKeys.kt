package mailbox.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 비밀번호를 칠 때의 두 설정. 가입하며 비밀번호를 정하는 화면과 설정에서 바꾼다.
 * 잠금 화면도 따라야 하므로 잠금을 풀기 전에 읽는다([Platform.mixPasswordKeys], [Platform.rubToOpen]).
 */
object PasswordKeys {
    /** 비밀번호 자판을 섞는지. 화면에서 읽으면 바꿀 때 다시 그려진다. */
    var mixed by mutableStateOf(true)
        internal set

    /** 비밀번호를 친 뒤 막대를 문질러야 넘기는지([mailbox.app.ui.SubmitPassword]). */
    var rub by mutableStateOf(false)
        internal set

    /**
     * 비밀번호가 숫자만인지. 그러면 잠금 화면의 자판이 숫자판으로 열린다. 맞는 비밀번호로 열었을 때와 바꾸기가 끝났을 때 적는다.
     * 비밀번호를 바꾸다 끊기면 실제와 어긋날 수 있으므로, 자판에는 판을 바꾸는 글쇠가 늘 있다.
     */
    var digits by mutableStateOf(false)
        internal set

    fun load(platform: Platform) {
        mixed = platform.mixPasswordKeys
        rub = platform.rubToOpen
        digits = platform.digitPassword
    }

    fun setDigits(platform: Platform, on: Boolean) {
        if (platform.digitPassword != on) platform.digitPassword = on
        load(platform)
    }

    /**
     * 섞기를 끄면 누른 자리가 곧 글자이므로 문지르기를 함께 켠다. 섞기를 켜면 함께 끈다.
     * 그 뒤에 문지르기만 따로 바꿀 수 있다([setRub]).
     */
    fun setMixed(platform: Platform, on: Boolean) {
        platform.mixPasswordKeys = on
        platform.rubToOpen = !on
        load(platform)
    }

    fun setRub(platform: Platform, on: Boolean) {
        platform.rubToOpen = on
        load(platform)
    }
}
