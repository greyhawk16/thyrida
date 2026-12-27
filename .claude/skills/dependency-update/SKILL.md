---
name: dependency-update
description: 라이브러리, Gradle 플러그인, GitHub Actions의 버전을 올리거나 새 라이브러리를 넣을 때, CI의 취약점 검사(vulnerabilities)가 실패했을 때 쓴다.
---

# 라이브러리 올리기

규칙은 `REVIEW.md`의 R-20이다. 여기에는 순서만 있다.

1. **어디에 들어가는지 본다.** `./gradlew :app:android:dependencyInsight --configuration releaseRuntimeClasspath --dependency <이름>`과 `./gradlew :server:dependencyInsight --configuration runtimeClasspath --dependency <이름>`. 둘 다 없으면 빌드나 시험에만 쓰는 것이다.
2. **변경 기록을 읽는다.** 지금 버전과 새 버전 사이를 공식 기록에서 읽는다. 동작이 바뀐 것, 새 권한, 외부로 보내는 것(R-13), 스스로 남기는 로그(R-01)를 찾는다.
3. **하나만 올린다.** 직접 쓰는 것은 `gradle/libs.versions.toml`에서 바꾼다. 다른 라이브러리가 데려온 것은 데려온 쪽을 먼저 올려 보고, 안 되면 `constraints`에 넣고 언제 지울지 적는다.
4. **해시를 다시 적는다.** 명령은 `TECHNICAL-KO.md`의 "시험"에 있다. 바뀐 줄에 예상하지 못한 라이브러리가 있으면 멈추고 까닭을 찾는다. 해시를 손으로 고치거나 검사를 끄지 않는다.
5. **시험하고 취약점을 다시 검사한다.** 명령은 `REVIEW.md`의 "검사"에 있다. libsignal이면 R-09의 긴 시험도 돌린다.

취약점이 우리 코드에서 닿지 않고 고친 버전도 없을 때만 `osv-scanner.toml`에 까닭과 기한을 적는다.

PR에는 옛 버전과 새 버전, 읽은 변경 기록의 링크, 함께 바뀐 라이브러리, 돌린 시험을 적는다.
