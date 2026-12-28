#!/bin/bash
# adb에 연결된 기기 한 대가 20명 방에서 얼마나 걸리는지 잰다. 나머지 19명과 서버는 이 컴퓨터에서 돈다.
# 글 보내기, 잠금 풀기, 밀린 글 받기, 기록이 가득 찬 방을 잰다.
# 기기에는 시험용 앱 두 개만 설치하고, 끝나면 지운다. 시험용 앱은 실제 앱과 이름이 같아서, 실제 앱이 설치된 기기에서는 돌리지 않는다.
# `./gradlew :app:android:phoneTestKit`이 만든 폴더 안에서 실행한다. adb와 JDK 21 이상이 필요하다.
# 사용법: ./speed-test.sh [기기 번호]   (기기가 하나뿐이면 번호를 주지 않아도 된다)
set -euo pipefail
cd "$(dirname "$0")"
PORT=18083
APPS=(mailbox.app.test mailbox.app)

device=${1:-}
if [[ -z $device ]]; then
    devices=()
    while read -r id; do devices+=("$id"); done < <(adb devices | awk '$2 == "device" {print $1}')
    [[ ${#devices[@]} == 1 ]] || { echo "연결된 기기가 하나여야 한다. 지금은 ${#devices[@]}대다. 기기 번호를 주면 그 기기에서 잰다"; exit 1; }
    device=${devices[0]}
fi

for app in "${APPS[@]}"; do
    # 실제로 쓰는 앱이 이미 있으면 덮어쓰지도 지우지도 않는다.
    ! adb -s "$device" shell pm path "$app" >/dev/null 2>&1 || { echo "$app 이 이미 설치되어 있다. 확인하고 직접 지운 뒤 다시 실행한다"; exit 1; }
done

work=$(mktemp -d)
crowd=
clean_up() {
    [[ -z $crowd ]] || kill "$crowd" 2>/dev/null || true
    for port in "$PORT" "$((PORT + 1))"; do adb -s "$device" reverse --remove "tcp:$port" 2>/dev/null || true; done
    for app in "${APPS[@]}"; do adb -s "$device" uninstall "$app" >/dev/null 2>&1 || true; done
    rm -rf "$work"
}
trap clean_up EXIT
java -cp "server/*" mailbox.harness.SpeedTrialKt "$work/crowd" "$PORT" "$work/ready" >"$work/log" 2>&1 &
crowd=$!
echo "컴퓨터에서 19명이 방을 만드는 중"
for _ in $(seq 300); do [[ -s $work/ready ]] && break; kill -0 "$crowd" 2>/dev/null || break; sleep 1; done
[[ -s $work/ready ]] || { tail -20 "$work/log"; exit 1; }
{ read -r server; read -r big; read -r old; } <"$work/ready"

adb -s "$device" install -t app.apk >/dev/null
adb -s "$device" install -t test.apk >/dev/null
# 옆 포트는 19명이 밀린 글을 다 보냈는지 폰이 알아보는 데 쓴다.
for port in "$PORT" "$((PORT + 1))"; do adb -s "$device" reverse "tcp:$port" "tcp:$port" >/dev/null; done
echo "기기: $(adb -s "$device" shell getprop ro.product.model | tr -d '\r')"
adb -s "$device" shell am instrument -w -r -e class mailbox.app.SpeedTest -e server "$server" -e big "$big" -e old "$old" \
    mailbox.app.test/androidx.test.runner.AndroidJUnitRunner >"$work/result" 2>&1 || true
grep '^측정: ' "$work/result" || true
if grep -q '^OK (1 test)' "$work/result"; then echo "끝"; else echo "실패"; cat "$work/result"; tail -20 "$work/log"; exit 1; fi
