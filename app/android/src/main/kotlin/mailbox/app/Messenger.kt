package mailbox.app

import android.os.SystemClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mailbox.core.AccessRefused
import mailbox.core.KeysBusy
import mailbox.core.KeysGone
import mailbox.core.LinkListener
import mailbox.core.LinkLost
import mailbox.core.Lock
import mailbox.core.Passwords
import mailbox.core.UnlockResult
import mailbox.core.meet
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import mailbox.protocol.ServerInvite
import mailbox.protocol.ServerPhrase

/** 앱이 지금 있는 큰 단계. 잠금을 풀기 전에는 대화에 관한 것이 아무것도 없다. */
sealed interface Stage {
    data object Loading : Stage

    /** 처음 설치해서 아직 언어를 고르지 않았다. */
    data object ChooseLanguage : Stage
    data class Join(val error: String? = null, val busy: Boolean = false) : Stage

    /** [invite]가 없으면 가입하다 끊긴 것을 잇는다. */
    data class NewPassword(val invite: ServerInvite?, val busy: Boolean = false, val error: String? = null) : Stage

    /** [waitUntil]은 [SystemClock.elapsedRealtime] 기준이다. */
    data class Locked(val busy: Boolean = false, val error: String? = null, val waitUntil: Long = 0) : Stage
    data class Open(val session: Session) : Stage
    data object Destroyed : Stage

    /** 폰에는 이상이 없는데 지금 열지 못한다. 지우는 단추를 보이지 않는다. */
    data class NotNow(val reason: String) : Stage

    /** 서버에 계정이 없거나 이 폰의 키가 없어졌다. 사용자가 확인하고 직접 지운다. */
    data class Unusable(val reason: String) : Stage
}

/** 가입, 잠금 해제, 열린 상태를 오가는 앱 전체의 흐름. */
class Messenger(
    private val platform: Platform,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val offlineLimitMs: Long = 30_000,
) {
    init {
        Language.current = Language.of(platform.language)
        PasswordKeys.load(platform)
    }

    /** 가입하며 비밀번호를 정하는 화면에서 바꾼다. 잠금 화면도 따르므로 암호화하지 않은 파일에 둔다. */
    fun setPasswordKeysMixed(on: Boolean) {
        PasswordKeys.setMixed(platform, on)
    }

    /** 언어는 비밀번호를 묻는 화면에서도 필요하므로 암호화하지 않은 파일에 둔다. */
    fun setLanguage(language: Language) {
        platform.language = language.tag
        Language.current = language
        current.compareAndSet(Stage.ChooseLanguage, Stage.Join())
        // 알림은 다른 프로세스에서 띄우므로 바뀐 것을 알려야 한다.
        platform.updateAlert()
    }

    private object Quiet : LinkListener {
        override fun onNewMail(mailbox: Id) = Unit
        override fun onClosed() = Unit
    }

    private val lock = Lock(platform.keys, platform.state, platform.hash, platform::deleteDatabase) { platform.dial(it, Quiet) }
    private val current = MutableStateFlow<Stage>(Stage.Loading)
    val stage: StateFlow<Stage> = current.asStateFlow()

    init {
        start()
    }

    /** 폰에 저장된 상태를 읽어 첫 화면을 정한다. */
    fun start() {
        current.value = Stage.Loading
        scope.launch {
            current.value = try {
                when (withContext(io) { lock.state() }) {
                    Lock.State.NEW -> if (platform.language == null) Stage.ChooseLanguage else Stage.Join()
                    Lock.State.JOINING -> Stage.NewPassword(null)
                    Lock.State.READY -> Stage.Locked()
                }
            } catch (_: KeysGone) {
                Stage.Unusable(NO_KEYS)
            } catch (_: MalformedException) {
                Stage.Unusable(NO_KEYS)
            } catch (_: Exception) {
                Stage.NotNow(KEYS_BUSY)
            }
        }
    }

    fun readInvite(text: String) {
        current.value = try {
            Stage.NewPassword(ServerInvite.decode(text))
        } catch (_: MalformedException) {
            Stage.Join(tr("서버 초대가 아니에요. 서버를 운영하는 사람에게 받은 QR인지 확인해 주세요."))
        }
    }

    /** 전화로 들은 문구로 서버를 찾는다. 문구가 맞는 서버인지 확인한 뒤에는 QR로 받은 초대와 같다. */
    fun readPhrase(phrase: ServerPhrase) {
        if ((current.value as? Stage.Join)?.busy != false) return
        current.value = Stage.Join(busy = true)
        scope.launch {
            current.value = try {
                Stage.NewPassword(withContext(io) { meet(phrase) { platform.dial(it, Quiet, unverified = true) } })
            } catch (_: AccessRefused) {
                Stage.Join(tr("이 문구는 쓸 수 없어요. 잘못 들었거나, 이미 썼거나, 24시간이 지났을 수 있어요."))
            } catch (_: LinkLost) {
                Stage.Join(tr("이 문구의 서버에 연결하지 못했어요. 문구와 인터넷 연결을 확인해 주세요."))
            }
        }
    }

    /**
     * [password]는 화면이 넘긴 배열이다. 가입과 잠금 풀기에 두 번 쓰고, 둘째가 끝난 뒤에 덮는다.
     * 열쇠는 다른 스레드가 만든다. 먼저 덮으면 0으로 찬 비밀번호로 가입되거나 그것이 서버로 간다.
     */
    fun setPassword(password: CharArray) {
        val stage = current.value as? Stage.NewPassword
        if (stage == null || stage.busy || password.all { it.isWhitespace() }) return password.fill(NONE)
        current.value = stage.copy(busy = true, error = null)
        scope.launch {
            try {
                withContext(io) {
                    if (stage.invite != null) lock.join(stage.invite, password) else lock.resumeJoin(password)
                }
                unlock(password)
            } catch (_: AccessRefused) {
                current.value = Stage.Join(tr("이 초대는 쓸 수 없어요. 이미 썼거나 24시간이 지났으면 새 초대를 받아 주세요. 새 초대도 안 되면 앱과 서버가 서로 맞는 버전인지 확인해 주세요."))
            } catch (_: LinkLost) {
                // 폰에는 이미 가입 중이라고 적혀 있으므로 초대를 다시 읽지 않고 잇는다.
                current.value = Stage.NewPassword(null, error = NO_SERVER)
            } catch (_: KeysBusy) {
                // 가입 중이라고 적기 전이면 초대가 아직 필요하다.
                val joining = withContext(io) { runCatching { lock.state() != Lock.State.NEW }.getOrDefault(stage.invite == null) }
                current.value = Stage.NewPassword(stage.invite.takeUnless { joining }, error = KEYS_BUSY)
            } catch (_: KeysGone) {
                current.value = Stage.Unusable(NO_KEYS)
            } finally {
                password.fill(NONE)
            }
        }
    }

    /**
     * [password]는 열쇠를 다 만든 뒤에 덮는다.
     * 바쁘다는 표시는 여기서 바로 켠다. 화면이 다시 그려지기 전에 단추가 두 번 눌리면 둘째에는 칸이 이미 비어 있고,
     * 그것을 시도하면 틀린 횟수를 하나 쓴다. 빈 비밀번호는 시도하지 않는다.
     */
    fun tryPassword(password: CharArray) {
        val stage = current.value as? Stage.Locked
        if (stage == null || stage.busy || SystemClock.elapsedRealtime() < stage.waitUntil || password.all { it.isWhitespace() }) {
            return password.fill(NONE)
        }
        current.value = Stage.Locked(busy = true)
        scope.launch {
            try {
                unlock(password)
            } finally {
                password.fill(NONE)
            }
        }
    }

    /** [password]는 부른 쪽이 덮는다. */
    private suspend fun unlock(password: CharArray) {
        current.value = Stage.Locked(busy = true)
        // 배열은 열쇠를 만든 뒤에 덮이므로 먼저 본다. 맞았을 때만 적는다.
        val digits = Passwords.isDigits(password)
        val result = try {
            withContext(io) { lock.unlock(password) }
        } catch (_: LinkLost) {
            current.value = Stage.Locked(error = NO_SERVER)
            return
        } catch (_: KeysBusy) {
            current.value = Stage.Locked(error = KEYS_BUSY)
            return
        } catch (_: KeysGone) {
            current.value = Stage.Unusable(NO_KEYS)
            return
        }
        current.value = when (result) {
            is UnlockResult.Unlocked -> {
                PasswordKeys.setDigits(platform, digits)
                Stage.Open(withContext(io) { Session(platform, result.access, scope, io, offlineLimitMs) })
            }
            is UnlockResult.Wrong -> Stage.Locked(
                error = wrong(result.remaining) + if (result.changing) " " + tr("비밀번호를 바꾸다가 끊겼어요. 예전 비밀번호와 새 비밀번호 가운데 하나로 열려요.") else "",
                waitUntil = after(result.waitSeconds),
            )
            is UnlockResult.Wait -> Stage.Locked(waitUntil = after(result.seconds))
            UnlockResult.Destroyed -> {
                stopAlert()
                Stage.Destroyed
            }
            UnlockResult.Missing -> Stage.Unusable(
                tr("서버에 이 계정이 없어요. 원격으로 지웠을 수도 있고, 서버에 문제가 생겼을 수도 있어요. 서버를 운영하는 사람에게 먼저 확인해 주세요."),
            )
        }
    }

    /** 몇 번 틀린 것은 흔하므로 [COUNT_FROM]번째부터 지워질 때까지 남은 횟수를 알린다. */
    private fun wrong(remaining: Int): String {
        val failures = Limits.MAX_FAILURES - remaining
        if (failures < COUNT_FROM) return tr("비밀번호가 달라요.")
        return tr("비밀번호를 {0}번 틀렸어요. {1}번 더 틀리면 모든 대화와 계정이 영구히 지워져요.", failures, remaining)
    }

    private fun after(seconds: Int) = if (seconds == 0) 0 else SystemClock.elapsedRealtime() + seconds * 1000L

    /** 이 폰의 키와 DB를 지우고 처음으로 돌아간다. */
    fun wipe() {
        scope.launch {
            withContext(io) { lock.wipe() }
            stopAlert()
            current.value = Stage.Join()
        }
    }

    /** 계정이 지워졌다. 잠금 밖에 둔 설정도 처음으로 돌린다. */
    private fun stopAlert() {
        setPasswordKeysMixed(true)
        PasswordKeys.setDigits(platform, false)
        platform.alert = false
        platform.updateAlert()
    }

    fun startOver() {
        current.value = Stage.Join()
    }

    /** 메모리를 지우고 끝낸다. 열려 있지 않아도 치던 비밀번호가 메모리에 있을 수 있다. */
    fun lock() {
        (current.value as? Stage.Open)?.session?.forget()
        platform.exit()
    }

    private companion object {
        const val NONE = '\u0000'
        const val COUNT_FROM = 5
        val NO_SERVER get() = tr("서버에 연결하지 못했어요. 인터넷 연결을 확인하고 다시 시도해 주세요.")
    }
}

internal val KEYS_BUSY get() = tr("이 폰의 보안 칩이 지금 답하지 않아요. 대화는 지워지지 않았어요. 잠시 뒤에 다시 해 보고, 계속 안 되면 폰을 껐다가 켜 주세요.")

/** 보안 칩에 있던 키를 잃었을 때 보여 줄 까닭. */
internal val NO_KEYS get() = tr("이 폰의 보안 칩에 있던 키를 쓸 수 없어요. 키가 없으면 이전 대화는 열 수 없어요.")
