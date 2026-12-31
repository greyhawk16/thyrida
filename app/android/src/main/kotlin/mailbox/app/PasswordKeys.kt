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
}
