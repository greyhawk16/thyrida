#!/bin/bash
# USB로 연결한 실제 폰에서 PhoneTest를 돌린다. 맥과 Linux에서 쓸 수 있다.
# `./gradlew :app:android:phoneTestKit`이 만든 폴더 안에서 실행한다. adb와 JDK 21 이상이 필요하다.
#
# 폰에는 시험용 앱 두 개만 설치하고, 끝나면 지운다. 다른 앱과 데이터는 건드리지 않는다.
set -euo pipefail
cd "$(dirname "$0")"
PORT=18080
APPS=(mailbox.app.test mailbox.app)

command -v adb >/dev/null || { echo "adb가 없다"; exit 1; }
[[ $(adb devices | grep -c 'device$') == 1 ]] || { echo "USB 디버깅을 허용한 폰이 정확히 한 대 연결되어 있어야 한다"; adb devices; exit 1; }
for app in "${APPS[@]}"; do
    # 실제로 쓰는 앱이 이미 있으면 덮어쓰지 않는다.
    ! adb shell pm path "$app" >/dev/null 2>&1 || { echo "$app 이 이미 설치되어 있다. 확인하고 직접 지운 뒤 다시 실행한다"; exit 1; }
done

work=$(mktemp -d)
server=
clean_up() {
    [[ -z $server ]] || kill "$server" 2>/dev/null || true
    adb reverse --remove "tcp:$PORT" 2>/dev/null || true
    for app in "${APPS[@]}"; do adb uninstall "$app" >/dev/null 2>&1 || true; done
    rm -rf "$work"
}
trap clean_up EXIT

java -cp "server/*" mailbox.harness.TrialServerKt "$work/server" "$PORT" "$work/invites" >"$work/log" 2>&1 &
server=$!
for _ in $(seq 100); do [[ -s $work/invites ]] && break; sleep 0.1; done
[[ -s $work/invites ]] || { cat "$work/log"; exit 1; }

adb install -t app.apk
adb install -t test.apk
adb reverse "tcp:$PORT" "tcp:$PORT"
adb shell am instrument -w -r -e class mailbox.app.PhoneTest -e invites "$(head -1 "$work/invites")" \
    mailbox.app.test/androidx.test.runner.AndroidJUnitRunner | tee "$work/result" |
    grep -E '^INSTRUMENTATION_STATUS: (result|stack)=|^OK|^FAILURES|^Tests run|^INSTRUMENTATION_(RESULT|FAILED)|Error|Exception' || true
echo "파기한 뒤 서버에 남은 가입자: $(java -cp "server/*" mailbox.server.MainKt members "$work/server" 2>/dev/null | wc -l | tr -d " ")명 (파기하지 않은 4명은 남는다)"
grep -q '^OK' "$work/result"
