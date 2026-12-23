#!/bin/bash
# adb에 연결된 에뮬레이터 세 대에 같은 앱을 설치하고 서로 대화시킨다. 실제 폰은 쓰지 않는다.
# `./gradlew :app:android:phoneTestKit`이 만든 폴더 안에서 실행한다. adb와 JDK 21 이상이 필요하다.
set -euo pipefail
cd "$(dirname "$0")"
PORT=18082

devices=()
while read -r id; do devices+=("$id"); done < <(adb devices | awk '$2 == "device" && $1 ~ /^emulator-/ {print $1}')
[[ ${#devices[@]} == 3 ]] || { echo "켜져 있는 에뮬레이터가 세 대여야 한다. 지금은 ${#devices[@]}대다"; exit 1; }

work=$(mktemp -d)
java -cp "server/*" mailbox.harness.TrialServerKt "$work/server" "$PORT" "$work/invites" >"$work/log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
for _ in $(seq 100); do [[ -s $work/invites ]] && break; sleep 0.1; done
[[ -s $work/invites ]] || { cat "$work/log"; exit 1; }

IFS=, read -ra invites < <(head -1 "$work/invites")
phrases=$(sed -n 2p "$work/invites")
for d in "${devices[@]}"; do
    adb -s "$d" install -r -t app.apk
    adb -s "$d" install -r -t test.apk
    adb -s "$d" reverse "tcp:$PORT" "tcp:$PORT"
done
tests=()
for i in 0 1 2; do
    adb -s "${devices[$i]}" shell am instrument -w -r -e class mailbox.app.TrioTest -e device "$i" \
        -e invite "${invites[$i]}" -e phrases "$phrases" mailbox.app.test/androidx.test.runner.AndroidJUnitRunner >"$work/result$i" 2>&1 &
    tests+=($!)
done
wait "${tests[@]}"
failed=0
for i in 0 1 2; do
    if grep -q '^OK (1 test)' "$work/result$i"; then echo "기기 $i: 통과"; else echo "기기 $i: 실패"; cat "$work/result$i"; failed=1; fi
done
exit $failed
