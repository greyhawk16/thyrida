# REVIEW.md

이 저장소의 PR을 리뷰할 때 지킬 규칙이에요. PR Review Lite의 Codex 리뷰는 기본 브랜치의 이 파일을 읽고, 규칙을 쓴 지적에 `[R-01]`처럼 ID를 붙여요.
Review rules for this repository. PR Review Lite's Codex review reads this file from the default branch and tags findings with rule IDs such as `[R-01]`.

## 규칙 / Rules

규칙마다 뒤에 있는 커밋이나 파일이 근거다. 새 기능은 새 브랜치에서 만들고 PR로 `main`에 반영한다. PR에서 있었던 일은 아래 "있었던 일" 표에 적는다. #1 전에는 `main`에 바로 커밋했으므로, 그때 있었던 일은 규칙에 적혀 있다.

- **R-01** · `server/`, `app/core/`, `app/android/src/main/` · 비밀번호, 열쇠, 초대, 대화, 가입자와 우편함 번호, IP를 로그와 예외 메시지에 넣지 않는다. 라이브러리가 스스로 남기는 로그도 본다. 사용자가 부른 `server invite`, `server members`의 출력만 예외다. Netty가 접속 실패한 IP를 남긴 적이 있다(`d19671e`). · 확인: `LogTest`, 바뀐 줄에서 `Log.`, `println`, `printStackTrace` 검색
- **R-02** · `app/android/src/main/kotlin/mailbox/app/ui/` · 글 칸은 모두 `PrivateTyping`으로 감싼다. 비밀번호 칸은 `secret = true`로 하고 단어 후보를 보여 주지 않는다. 감싸지 않은 비밀번호가 자동 완성을 거쳐 `system_server`에 남은 적이 있다(`99e1971`, `a6eca7e`). · 확인: `grep -rn 'TextField(' app/android/src/main`의 결과마다 바로 위에 `PrivateTyping`이 있는지, `ScreenTest.passwordUsesOwnKeyboard`
- **R-03** · `MainActivity.kt`, `Messenger.kt`, `Session.kt` · 잠그는 길과 오류로 꺼지는 길은 모두 `Platform.exit()`를 거쳐 `Wipe.wipeAndExit()`로 끝난다. 화면만 닫거나 `Access.forget()`만 부르고 프로세스를 남기지 않는다(`c41b193`, `982b8f4`). · 확인: 새 종료 경로마다 호출을 따라간다, `ScreenTest.offlineTooLongLocks`
- **R-04** · `app/android/src/main/jni/` · 스레드를 세운 뒤에는 malloc을, 덮어쓰기 시작한 뒤에는 libc를 부르지 않는다. Keystore(`KeystoreKeys.kt`)에 넘기는 값에는 비밀을 그대로 넣지 않는다. `MADV_PAGEOUT`은 다시 넣지 않는다(`4a7cd06`, 갤럭시 A37의 커널이 멈춘 시각과 겹쳤다). · 확인: `wipe.c` 머리말의 순서와 바뀐 줄을 대조, `LockTest.keyStoreSeesNoSecrets`
- **R-05** · 메모리에 닿는 변경(`jni/`, `Wipe.kt`, `Session.kt`, 글 칸, libart에 기대는 코드) · "메모리에 남지 않는다"는 말은 `forensic-test.sh`를 되풀이한 횟수, Android 버전, 실패한 횟수를 함께 적을 때만 받아들인다. 한 번 통과한 뒤 되풀이해 보니 남은 적이 있고, Android 14에서는 통과했는데 17에서는 열쇠 두 개가 남았다. 이 시험은 스왑을 끄고 돌리므로 zram에 남는 것은 찾지 못한다. · 확인: 커밋이나 PR 설명의 시험 기록
- **R-06** · `Platform.kt`, `LocalStore.kt`, `CipherDb.kt` · 폰에 새로 저장하는 것은 SQLCipher DB에 넣는다. 암호화하지 않은 파일에는 잠금 화면에서도 필요하고 비밀이 아닌 것만 둔다(지금은 `language`, `alert`, `password-keys`). 파일은 `noBackupFilesDir`에 둔다. 클립보드와 사진 앱에는 `Carry.kt`로 초대만, 경고를 확인한 뒤에 내보낸다. · 확인: 바뀐 줄에서 `File(`, `SharedPreferences`, `rememberSaveable` 검색
- **R-07** · `AlertService.kt`, `Lock.watch`, `Core.watch` · 알림 프로세스는 비밀번호, 대화 열쇠, 폰 DB를 받지 않고, 그 연결로는 새 메시지가 있다는 것만 알 수 있다. 알림에 보낸 사람과 내용을 넣지 않는다. · 확인: `CoreTest.watchNeedsKey`, `CoreTest.alerts`, `forensic-test.sh`의 `alert` 단계
- **R-08** · `server/.../Members.kt`, `LockFile.kt` · 틀린 횟수를 디스크에 확정한 뒤에 답한다. 파기는 표시 → 서버 조각 덮어쓰기 → 보관함 → 가입자 순서다. 비밀이 든 서버 파일은 `Region.wipe`, `destroyFile`, `scrubJournal`로 덮어쓴다. 가입자마다 파일을 만들지 않는다. 서버에 계정이 없다는 답만으로 폰을 지우지 않는다. · 확인: `CoreTest.tenFailuresDestroy`, `CoreTest.attemptNumber`, `CoreTest.filesDoNotNameMembers`, `SqliteTest`, `LockTest.remoteRemoval`, `volume-check.sh`
- **R-09** · `Engine.kt`, `Invites.kt`, `Vault.kt`, `SignalStore.kt`, `VaultFile.kt` · TECHNICAL-KO.md의 "지켜야 하는 순서"를 바꾸지 않는다. 세션을 저장하기 전에 암호문을 내보내지 않고, "받음"이 서버에 들어가기 전에 우편함에서 지우지 않는다. 새 단계를 넣으면 `Step`에도 넣는다. · 확인: `KillFuzzTest`, `SigKillTest`
- **R-10** · `Core.kt`, `Mailboxes.kt`, `Members.kt`, `infra/` · 서버 디스크에 누가 어느 우편함을 쓰는지, 접속하거나 시도한 시각, IP를 남기지 않는다. 우편함 순번은 우편함마다 따로 매긴다. AWS에서 플로우 로그처럼 IP를 남기는 기능을 켜지 않는다. · 확인: 바뀐 `CREATE TABLE`과 `infra/main.tf`, `volume-check.sh`
- **R-11** · `KtorLink.kt`, `Meeting.kt`, `Tls.kt` · TLS 1.3만 쓰고, 초대로 받은 지문과 다른 인증서는 거절한다. `unverified = true`는 `Messenger.readPhrase`에서만 쓰고, `meet`이 서버의 증명을 확인하기 전에는 비밀을 보내지 않는다. · 확인: `TlsTest`, `grep -rn 'unverified = true' app/*/src/main`
- **R-12** · 암호 코드 전체 · 새 암호 방식을 만들지 않고 libsignal, `Seal`, `derive`, Argon2id를 쓴다. 무작위 값은 `SecureRandom`에서, 비밀의 비교는 `MessageDigest.isEqual`로 한다. 새 열쇠는 `derive`에 새 용도 이름을 준다. 잠금이 풀린 동안 들고 있는 열쇠는 `Secret`에 두고, 다 쓰면 `wipe()`한다(`5d11579`). 비밀번호 규칙이나 Argon2id 값을 낮추지 않는다. 숫자만 6자리 이상을 받는 것은 사용자가 정한 예외이고(`Passwords.checkDigits`), 이보다 더 낮추지 않는다. 값을 가려 칩에 맡기는 계산(`Blind.kt`)도 계획과 비판을 거친 예외다. 점 연산은 플랫폼의 ECDH로만 하고, 시험 벡터(`blind-vectors.txt`)와 어긋나게 바꾸지 않는다. · 확인: `Crypto.kt`, `Lock.kt`, `PasswordsTest`, `BlindTest`
- **R-13** · `AndroidManifest.xml`, `MainActivity.kt` · `FLAG_SECURE`, 자동 완성과 화면 수집 끄기, `allowBackup="false"`를 유지한다. 새 권한, `exported="true"`, 외부 전송 라이브러리(분석, 오류 보고, 푸시)에는 이유가 있어야 한다. · 확인: 바뀐 줄
- **R-14** · `jni/`, `app/core/`, `server/`, `KeystoreKeys.kt` · 도구가 매긴 위험 점수가 낮아도 사람이 보기 전에는 합치지 않는다. 도구는 경로 이름만 보므로 메모리를 지우는 코드를 고친 `7c2c520`도 32점(🟠)이고, 자동 머지를 켜면 CI 통과만으로 합쳐질 수 있다. 그래서 자동 머지는 쓰지 않는다. · 확인: `python3 .claude/skills/pr-review-lite/kit/review.py local . --base 7c2c520~1 --head 7c2c520 --markdown`
- **R-15** · `Lock.kt`, `AtomicStateFile.kt`, `Members.changePassword` · 비밀번호 변경은 폰에 둘 다 저장(폴더까지 `fsync`)하고 새것이 열리는지 확인 → 서버 조각 교체 → 폰에서 예전 것 지우기 순서다. 서버 조각을 먼저 바꾸면 도중에 꺼졌을 때 다시는 열 수 없다. 열쇠를 버린 뒤(`forgotten`)에는 서버에 보내지 않는다. · 확인: `LockTest.killedWhileChanging`, `LockTest.lostChangeSettles`, `CoreTest.changesPassword`
- **R-17** · `scrub/` · 파일은 `Scrub.clean`을 거치지 않고 보내지 않는다. 모르는 조각은 버리거나 `all = false`로 알리고, 다 지웠다고 추측하지 않는다. 아는 부품의 목록(`KNOWN`, `CODEC` 등)에 이름을 더할 때는 사람, 시각, 경로를 적는 자리가 없는지 규격에서 확인한다. PDF는 지운 뒤에 다시 훑는다(`LEFTOVER`). · 확인: `ScrubTest`
- **R-18** · `app/`, `protocol/` · Android 12(minSdk 31)에 없는 함수를 부르지 않는다. 새 함수를 쓰려면 `SDK_INT`를 확인하고 부른다. JDK에서 도는 시험은 이것을 잡지 못한다. · 확인: `ApiLevelTest`
- **R-19** · `Shield.kt`, `App.kt`, `MainActivity.kt` · 화면 캡처는 처음에 막혀 있고, `FLAG_SECURE`는 `Shield`에서만 바꾼다. 막을 화면은 막기가 적용된 뒤에 그리고, 막기는 막던 화면이 사라진 뒤에 푼다(`untilDrawn`). 허용해도 잠금 화면, 비밀번호를 넣는 화면, 사라지는 메시지, 최근 앱 미리보기는 막는다. · 확인: `ScreenTest.screenshotsOnlyWhereAllowed`
- **R-16** · `Attachment.kt`, `Album.kt`, `Engine.kt`, `Pictures.kt`, `server/.../Parcels.kt`, `server/.../Album.kt` · 사진을 여는 열쇠는 보관함의 메시지에만 두고 폰 DB와 서버에는 두지 않는다. 올릴 때마다 번호와 열쇠를 새로 뽑는다. 상대가 보낸 크기, 조각 수, 이름, 형식은 쓰기 전에 확인하고 JPEG가 아니면 해독하지 않는다. 보내는 사진은 픽셀만 다시 압축한다. 받은 사진은 `Scrub`으로 그림이 아닌 조각을 뺀 뒤 해독한다. 칸은 사진이 서버에 있는 것을 확인한 뒤에 잡고, 잡을 때 하루 몫을 세고, 모자라면 가장 많이 쓰는 상대의 것부터 놓아준다. 서버의 두 자리는 미리 채운 파일을 제자리에서 덮어쓰고, 누가 올렸는지 적지 않는다. · 확인: `EngineTest`의 사진 시험, `KillFuzzTest`, `ScreenTest.onlySmallJpegsAreDecoded`, `volume-check.sh`
- **R-20** · `gradle/libs.versions.toml`, `build.gradle.kts`, `gradle/verification-metadata.xml`, `osv-scanner.toml` · 라이브러리는 하나씩 올리고, 변경 기록에서 읽은 것을 PR에 적는다. 함께 바뀐 다른 라이브러리와 해시도 본다. 앱이나 서버에 들어가는 것의 취약점은 고치거나, 우리 코드에서 닿지 않는 까닭과 90일 안의 기한을 `osv-scanner.toml`에 적는다. CameraX가 데려온 Guava 32.0.1에 GHSA-xxph-c9ww-hj94가 있었다. · 확인: `tests.yml`의 `vulnerabilities`, 해시 파일의 바뀐 줄
- **R-21** · `LocalStore.kt`, `Album.kt`, `SignalStore.kt`, `VaultFile.kt`, `LockFile.kt`, `OldFiles.kt`, `Wire.kt` · 저장 형식이나 통신 형식을 바꾸면 옛 버전이 만든 것을 새 버전으로 여는 시험을 함께 넣는다. 열과 표는 더하기만 하고, 지우거나 이름을 바꾸는 것은 옛것을 쓰는 버전이 없어진 뒤에 따로 한다. `msgctl update`는 새 서버가 켜지지 않으면 옛 버전으로 돌아가므로, 옛 서버가 새 데이터를 만나도 가입자나 보관함을 지우지 않아야 한다. 백업이 없어 잘못 옮기면 되살릴 수 없다. 예전 서버 프로그램이 읽지 못하게 바꿀 때는 `Format.kt`의 번호를 올리고 변환을 넣는다. 변환은 중간에 죽어도 다시 돌려 끝낼 수 있어야 하고, 그 릴리스는 `storage: changed`로 서명한다. · 확인: `EngineTest.opensOldDatabase`, `CoreTest.movesOldFiles`, `FormatTest.killed`
- **R-22** · 시험과 `.github/workflows/` · 통과시키려고 검사를 약하게 하지 않는다. 시험을 지우거나 건너뛰기, 확인문 빼기, 기다리는 시간 늘리기, `fuzz.runs`와 `sigkill.seconds` 줄이기, `allWarningsAsErrors` 끄기, `@Suppress`, `osv-scanner.toml`의 예외는 PR에 까닭이 없으면 막는다. · 확인: 바뀐 줄에서 `@Disabled`, `@Ignore`, `assume`, `@Suppress`, `-x`, `continue-on-error`와 지워진 `assert` 검색
- **R-23** · 버그를 고치는 모든 변경 · 고치기 전에는 실패하고 고친 뒤에는 통과하는 시험을 함께 넣고, 고치기 전에 실패한 것을 확인했다고 PR에 적는다. 에뮬레이터나 폰에서만 나타나 시험을 넣을 수 없으면, 재현한 방법과 횟수를 적는다. · 확인: PR 설명, 고친 코드만 되돌리고 그 시험을 다시 돌리기

## 검사 / Checks

`main`에 올릴 때와 PR마다 `.github/workflows/tests.yml`이 아래의 처음 두 줄과 `volume-check.sh`, 취약점 검사를 돌린다. `nightly.yml`은 밤마다 이것들과 R-09의 긴 시험을 `main`에서 돌린다. 나머지는 리뷰하는 쪽이 직접 돌리고, 돌리지 않은 것은 "확인하지 않음"이라고 적는다.

- 모든 변경: `./gradlew test` (JDK 21. Android SDK가 없으면 앱의 화면 시험은 빠진다)
- 앱 화면: `./gradlew :app:android:testTrialUnitTest` (Android SDK 필요)
- R-09에 닿으면: `./gradlew :app:harness:test --tests '*KillFuzz*' -Dfuzz.runs=3000`과 `./gradlew :app:harness:test --tests '*SigKill*' -Dsigkill.seconds=300`
- 서버의 저장과 파기: `sudo app/harness/volume-check.sh` (Linux root 필요)
- R-20에 닿으면: `./gradlew :server:shippedLibraries :app:android:shippedLibraries` 뒤에 `osv-scanner scan source --config osv-scanner.toml -L server/build/shipped/gradle.lockfile -L app/android/build/shipped/gradle.lockfile`
- R-02~R-05와 R-07에 닿으면: `./gradlew :app:android:phoneTestKit`으로 만든 폴더의 `forensic-test.sh`를 지원하는 Android 버전마다 되풀이 (에뮬레이터 필요)

## 위험 경로 / Risky paths

- REVIEW.md · 🟠 32 · #1
- app/android/forensic-test.sh · 🟠 32 · #1, #3
- app/android/src/androidTest/kotlin/mailbox/app/ForensicTest.kt · 🟠 32 · #1
- app/android/src/main/kotlin/mailbox/app/Shield.kt · 🟠 32 · #1
- app/android/src/main/kotlin/mailbox/app/ui/App.kt · 🟠 32 · #1
- app/android/src/test/kotlin/mailbox/app/ScreenTest.kt · 🟠 32 · #1
- infra/VERSION · 🟠 32 · #2
- infra/INSTALL · 🟠 32 · #3
- infra/README-KO.md · 🟠 32 · #3
- infra/README.md · 🟠 32 · #3

## 있었던 일 / History

| PR | 상태 / State | 위험 / Risk | 바뀐 곳 / Files | 의도 / Intent | 물을 것 / Question |
| --- | --- | --- | --- | --- | --- |
| #1 Keep blocked screens out of screen recordings | closed | 🟠 32 | REVIEW.md, app/android/forensic-test.sh, app/android/src/androidTest/kotlin/mailbox/app/ForensicTest.kt, app/android/src/main/kotlin/mailbox/app/Shield.kt, app/android/src/main/kotlin/mailbox/app/ui/App.kt, app/android/src/test/kotlin/mailbox/app/ScreenTest.kt | 캡처를 허용한 채 녹화할 때 막아 둔 화면이 한두 장 찍히던 문제를 고친다 | 없음 / None |
| #2 Server 0.1.11: photos and files | closed | 🟠 32 | infra/VERSION | 서버 0.1.11 이미지를 공개한다 | 없음 / None |
| #3 Install server 0.1.11 | closed | 🟠 32 | app/android/forensic-test.sh, infra/INSTALL, infra/README-KO.md, infra/README.md | 설치와 업데이트 안내가 서버 0.1.11을 가리키게 한다 | 없음 / None |

## 근거 / Source

PR 3건 / 3 PRs · `greyhawk16/thyrida` 열린 PR 전체와 최근 30일 안에 업데이트된 닫힌 PR / all open PRs and closed PRs updated in the last 30 days
