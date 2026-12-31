# Thyrida

Android용 E2EE 메신저와 가입자가 직접 돌리는 서버. 구조, 시험, 지켜야 하는 순서는 [TECHNICAL-KO.md](TECHNICAL-KO.md)에 있다.

- 코드를 고치기 전에 [REVIEW.md](REVIEW.md)에서 고칠 경로의 규칙을 읽는다. 스킬이나 다른 안내와 다르면 `REVIEW.md`가 맞다.
- 새 기능은 새 브랜치에서 만들고 PR로 `main`에 반영한다. `main`에 바로 커밋하지 않는다.
- PR은 그 기능이 다 끝났을 때만 `main`으로 보낸다. 중간 단계마다 쪼개 올리지 않고 작업 브랜치에서 끝까지 만든다.
- 새 기능은 코드 리뷰를 통과한 다음에 PR을 연다. 초안(Draft) PR도 그 전에는 열지 않는다.
  1. 작업 브랜치에서 기능을 끝내고, `REVIEW.md`의 "검사"에서 고친 경로에 맞는 시험을 돌린다. GitHub의 시험은 PR을 열어야 돌기 때문이다.
  2. 리뷰받을 커밋을 작업 브랜치에 올리고 코드 리뷰를 받는다.
  3. 지적을 고쳐 커밋하고 다시 리뷰받는다. 고칠 지적이 남지 않으면 통과다.
  4. `main`으로 PR을 연다.
- 문서는 한국어판(`-KO.md`)이 기준이고, 영어판과 한 커밋에서 함께 고친다.
- `infra/VERSION`을 바꿔 `main`에 합치면 서버 이미지가 공개된다. 시키지 않았으면 바꾸지 않는다.
- 자동 머지는 쓰지 않는다.
- 복제한 뒤 커밋하기 전에 `cp .githooks/commit-msg .githooks/pre-push "$(git rev-parse --git-path hooks)/"`로 개인 이메일 검사를 켠다. `--no-verify`로 건너뛰지 않는다.

## 시험

- 전체: `./gradlew test` (JDK 21)
- 하나만: `./gradlew :app:harness:test --tests '*EngineTest.opensOldDatabase'`
- 앱 화면: `./gradlew :app:android:testTrialUnitTest` (`ANDROID_HOME` 필요)
- 그 밖에 경로마다 더 돌릴 것은 `REVIEW.md`의 "검사"에 있다. 돌리지 못한 것은 "확인하지 않음"이라고 적는다.
