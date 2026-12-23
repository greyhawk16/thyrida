# mailbox-messenger

폰을 압수해 디지털 포렌식을 해도 지난 대화를 복구하지 못하게 하는 것을 목표로 하는 Android 1:1 메신저.
대화는 암호화해 서버의 보관함에만 두고, 메시지는 주인이 표시되지 않는 우편함으로 전달한다.

> **아직 쓰면 안 된다.** TLS가 없어 USB로 연결한 시험용 서버에서만 쓸 수 있다.

## 구조

| 폴더 | 내용 |
| --- | --- |
| `protocol/` | 앱과 서버가 함께 쓰는 통신 형식과 상한 |
| `server/` | Ktor 서버. 우편함(SQLite)과 보관함(고정 크기 파일) |
| `app/core/` | 앱의 본체. 순수 Kotlin이라 Android 앱이 그대로 가져다 쓴다 |
| `app/android/` | Android 앱: 화면, Keystore, SQLCipher, Argon2id와 실제 폰 시험 |
| `app/harness/` | PC에서 엔진을 돌리는 도구와 강제 종료 시험. 앱에는 들어가지 않는다 |

Terraform이 들어갈 `infra/`는 아직 없다. `app/android`는 Android SDK가 있을 때만(`ANDROID_HOME`이나 `local.properties`) 빌드에 들어간다.

## 시험

JDK 21 이상이 필요하다.

```
./gradlew test
```

통과 기준은 "모든 단계 사이에서 강제 종료해도 일반 메시지의 유실과 중복, 메시지 키 재사용이 없다"이다. 두 가지 방법으로 확인한다.

- **`KillFuzzTest`**: 폰 세 대와 서버를 한 프로세스에서 돌리며 `Step`의 모든 지점, 서버의 보관함 쓰기 도중, 요청과 응답 사이에서 무작위로 끊는다. 실패하면 시드가 나온다. libsignal의 키는 매번 무작위라 완전히 똑같이 재현되지는 않는다.
  `./gradlew :app:harness:test --tests '*KillFuzz*' -Dfuzz.runs=3000 -Dfuzz.seed=1`
- **`SigKillTest`**: 앱 두 개와 서버를 실제 프로세스로 띄워 소켓으로 대화시키며 `kill -9`로 죽인다.
  `./gradlew :app:harness:test --tests '*SigKill*' -Dsigkill.seconds=300`

- **`volume-check.sh`**: 새 ext4 볼륨에서 서버를 쓰고 파기한 뒤, 볼륨 전체에서 서버 조각과 덮어쓴 보관함 내용을 찾는다. Linux root가 필요하다.
  `sudo app/harness/volume-check.sh`
- **`PhoneTest`**: USB로 연결한 폰에서 Argon2id 기준값, 폰 DB 암호화, 잠금 해제 시간, 10번 실패 파기를 시험한다. 시험용 서버는 기다리는 시간을 200배 빠르게 돌린다.
  `./gradlew :app:android:phoneTestKit && app/android/build/phone-test/phone-test.sh`

- **`ScreenTest`**: 실제 화면을 엔진, 서버와 함께 PC에서 돌린다. 보안 칩, 카메라, SQLCipher만 다른 것으로 바꿨다. 화면 그림은 `app/android/build/screens`에 남는다.
  `./gradlew :app:android:testDebugUnitTest`
- **`DataUseTest`**: 상대 10명, 메시지 200개, 잠금 해제 20번인 하루의 데이터를 센다. 지금은 약 4.5 MB다.

- **`TrioTest`**: 에뮬레이터 세 대에 같은 앱을 설치하고 문구로 연결해 서로 대화시킨다. `trio-test.sh`로 돌린다.

폰 한 대로 써 보려면 `phoneTestKit`을 만든 뒤 `app/android/build/phone-test/try-app.sh`를 실행한다. 이 컴퓨터에 시험용 서버와 자동으로 답하는 상대를 띄우고 QR을 보여 준다.

`SigKillTest`까지는 프로세스 종료만 시험한다. 정전처럼 OS까지 멈추는 경우는 fsync 순서로 대비했지만 시험하지 않았다.

## 지켜야 하는 순서

순서를 바꾸면 메시지를 잃거나 메시지 키를 두 번 쓴다. `Engine.kt`를 고칠 때 확인한다.

- **일반 받기:** 봉투 열기 → 복호화 → 보관함 → 세션과 받은 번호를 한 번에 저장 → "받음" 확인 → 우편함에서 삭제
- **일반 보내기:** 밀린 받기 → 보관함과 전송 대기 목록 → 암호화 → 세션 저장 → 전송 → "보냄"
- **burn-after-read 받기:** 대화를 열 때 복호화 → 화면 → 저장 → "받음" 확인 → 삭제. 도중에 종료되면 한 번 더 보일 수 있다
- **burn-after-read 보내기:** 밀린 받기 → 암호화 → 세션 저장 → 전송. 전송 전에 종료되면 사라진다
- **자동 재전송:** 열지 않은 burn-after-read 메시지가 있으면 그 대화를 열 때까지 미룬다. libsignal이 최근 수신 체인 5개의 키만 두기 때문이다

보관함에 쓰기 전에는 새 표식과 칸 번호를 폰 DB에 적는다. 그래서 응답이 끊겨도 다음 접속 때 쓰였는지 알 수 있고, 서버가 예전 내용을 주면 `VaultRolledBack`이 난다.

**상대를 지울 때:** 보관함의 대화 → 내 우편함에 남은 것 → 폰 DB의 이름과 열쇠. 도중에 꺼지면 연락처가 남으므로 다시 지울 수 있다. 상대에게는 알리지 않는다. 다 쓴 초대는 이름 없이 해시만 24시간 남겨, 같은 QR을 다시 비추면 알아본다.

## 잠금과 파기

- 열려면 비밀번호, 폰의 보안 칩, 서버 조각이 모두 필요하다. 계산 순서는 `Lock.kt`에 있다
- **확인:** 틀린 횟수를 디스크에 먼저 올린 뒤 비교한다. 거꾸로 하면 비교 직후 전원을 끊어 횟수 제한을 피할 수 있다
- **서버 파기:** 파기 표시 → 서버 조각 덮어쓰기 → 보관함 삭제 → 가입자 삭제. 도중에 꺼지면 다시 켤 때 마저 한다
- **폰 파기:** Keystore 키 → DB → 잠금 파일. 도중에 꺼져도 남은 파일을 열 수 없다
- 서버에 계정이 없다는 응답만으로는 폰을 지우지 않는다. 서버가 잘못됐을 수도 있기 때문이다

갤럭시 A37(Android 16)에서 잰 값: 잠금 해제 전체 0.55초(Argon2id 0.33초, USB로 이은 서버), 키 세 개는 모두 TEE에 있다. StrongBox는 쓸 수 없었다. 10번 틀리는 데 기다려야 하는 시간은 모두 111분이다.

앱은 화면이 꺼지거나, 다른 앱으로 옮기고 5초가 지나거나, 5분 동안 만지지 않으면 프로세스를 끝낸다. 뒤로 간 앱을 오래 두지 않는 까닭은, Android가 10초쯤 뒤에 앱을 얼리면 화면이 꺼졌다는 알림도 타이머도 받지 못해 열쇠가 메모리에 남기 때문이다.

서버 초대는 `server invite <데이터 폴더> <앱이 접속할 주소>`로 만든다.

## 라이선스

[AGPL-3.0](LICENSE). libsignal이 AGPL이기 때문이다.
