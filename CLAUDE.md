# Thyrida

Android용 E2EE 메신저와 가입자가 직접 돌리는 서버. 구조, 시험, 지켜야 하는 순서는 [TECHNICAL-KO.md](TECHNICAL-KO.md)에 있다.

- 코드를 고치기 전에 [REVIEW.md](REVIEW.md)에서 고칠 경로의 규칙을 읽는다. 스킬이나 다른 안내와 다르면 `REVIEW.md`가 맞다.
- 새 기능은 새 브랜치에서 만들고 PR로 `main`에 반영한다. `main`에 바로 커밋하지 않는다.
- PR은 그 기능이 다 끝났을 때만 `main`으로 보낸다. 중간 단계마다 쪼개 올리지 않고 작업 브랜치에서 끝까지 만든다. 며칠 걸리는 기능은 PR을 초안(Draft)으로 열어 검사만 받다가, 다 끝나면 초안 표시를 떼고 알린다.
- 문서는 한국어판(`-KO.md`)이 기준이고, 영어판과 한 커밋에서 함께 고친다.
- `infra/VERSION`을 바꿔 `main`에 합치면 서버 이미지가 공개된다. 시키지 않았으면 바꾸지 않는다.
- 자동 머지는 쓰지 않는다.

## 시험

- 전체: `./gradlew test` (JDK 21)
- 하나만: `./gradlew :app:harness:test --tests '*EngineTest.opensOldDatabase'`
- 앱 화면: `./gradlew :app:android:testTrialUnitTest` (`ANDROID_HOME` 필요)
- 그 밖에 경로마다 더 돌릴 것은 `REVIEW.md`의 "검사"에 있다. 돌리지 못한 것은 "확인하지 않음"이라고 적는다.
