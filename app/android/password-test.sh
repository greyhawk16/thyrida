#!/bin/bash
# 에뮬레이터에서 진짜 앱의 비밀번호 화면 셋에 비밀번호를 치고, 치자마자 앱의 메모리에서 비밀번호와 그 앞부분을 찾는다.
# 단추를 누른 뒤와 앱을 잠근 뒤에도 찾는다. 옛 앱과 새 앱을 견주는 데 쓰므로, 나왔다고 실패로 끝나지 않는다. 숫자만 적는다.
# `./gradlew :app:android:phoneTestKit`이 만든 폴더 안에서 실행한다. adb와 JDK 21 이상, `adb root`가 되는 google_apis 이미지가 필요하다.
#   ./password-test.sh <emulator-포트> <AVD 폴더(.avd)> [결과 폴더] [앱 APK] [시험 APK]
# 끝 코드: 0 쟀다, 1 시험이 끝까지 돌지 못했다, 2 메모리를 제대로 보지 못해 무효다.
set -euo pipefail
device=$1
avd=$(cd "$2" && pwd)
out=${3:-$(mktemp -d)}
apk=${4:-app.apk}
test_apk=${5:-test.apk}
[[ $device == emulator-* ]] || { echo "에뮬레이터에서만 돌린다"; exit 1; }
mkdir -p "$out"
out=$(cd "$out" && pwd)
cd "$(dirname "$0")"
PORT=18084
CANARY_PAGES=256
phone() { adb -s "$device" "$@"; }

phone root >/dev/null 2>&1 || true
phone wait-for-device
[[ $(phone shell id -u | tr -d '\r') == 0 ]] || { echo "root가 되지 않는다"; exit 1; }
# 압축된 스왑에 들어간 메모리는 검색에 걸리지 않는다.
phone shell 'for z in $(tail -n +2 /proc/swaps | cut -d" " -f1); do swapoff $z; done'
wake() { phone shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; svc power stayon true'; }
wake
phone uninstall mailbox.app >/dev/null 2>&1 || true
phone install -r -t "$apk"
phone install -r -t "$test_apk"
phone shell 'settings put system accelerometer_rotation 0; settings put system user_rotation 0'
phone shell pm grant mailbox.app android.permission.CAMERA
phone shell pm grant mailbox.app android.permission.POST_NOTIFICATIONS
phone shell setprop debug.mailbox.forensic 0
phone reverse "tcp:$PORT" "tcp:$PORT"

# decoy는 어디에도 치지 않는다. 이것이 나오면 우연히 맞는 것을 세고 있는 것이다.
word() { python3 -c 'import secrets; print("".join(secrets.choice("abcdefghijklmnopqrstuvwxyz") for _ in range(20)))'; }
first=$(word) second=$(word) control=$(word)
printf '%s\n' "first $first" "second $second" "decoy $(word)" "control $control" >"$out/words"
masked() { tr a-z n-za-m <<<"$1"; }

rm -rf "$out/robot" "$out/needles" "$out/invites" "$out/counts"
: >"$out/needles"
java -cp "server/*" mailbox.harness.ForensicRobotKt "$out/robot" "$PORT" "$out/invites" "$out/needles" >"$out/robot.log" 2>&1 &
robot=$!
finish() {
    kill "$robot" 2>/dev/null || true
    [[ -z ${live:-} ]] || phone shell "kill -9 $live" >/dev/null 2>&1 || true
}
trap finish EXIT
canary=$(openssl rand -hex 16)
echo "canary-live $(printf %s "$canary" | xxd -p | tr -d '\n')" >"$out/canaries"
# exec-out은 표준 입력을 폰에 넘기지 않는다.
echo "$canary" | phone shell "CLASSPATH=\$(pm path mailbox.app.test | cut -d: -f2) app_process /system/bin mailbox.app.Canary $CANARY_PAGES" >"$out/canary" 2>&1 &
for _ in $(seq 100); do grep -q '^ready' "$out/canary" && break; sleep 0.1; done
live=$(sed -n 's/^ready \([0-9]*\).*/\1/p' "$out/canary")
[[ -n $live ]] || { cat "$out/canary"; exit 1; }
for _ in $(seq 200); do [[ -s $out/invites ]] && break; sleep 0.1; done
[[ -s $out/invites ]] || { cat "$out/robot.log"; exit 1; }

start() {
    result="$out/result-$1"
    shift
    phone shell am instrument -w -r -e class mailbox.app.PasswordTest -e control "$control" -e first "$(masked "$first")" -e second "$(masked "$second")" "$@" \
        mailbox.app.test/androidx.test.runner.AndroidJUnitRunner >"$result" 2>&1 &
}
reached() {
    for _ in $(seq 200); do grep -q "stage=$1" "$result" && return; sleep 1; done
    cat "$result" "$out/robot.log"
    echo "$1 까지 가지 못했다"
    exit 1
}
search() { java -cp "server/*" mailbox.harness.PasswordSearchKt "$out/words" "$1" 2>"$out/$2.where" | sed "s/^/$2 /" | tee "$out/$2" | tee -a "$out/counts"; }
# 앱은 5분 동안 손대지 않으면 잠근다. 시험이 누르는 것은 손댄 것으로 치지 않으므로, 글자를 넣지 않는 글쇠를 한 번 보낸다.
touch_app() { phone shell input keyevent KEYCODE_SHIFT_LEFT; }
go() { touch_app; phone shell setprop debug.mailbox.forensic "$1"; }
# 앱이 가진 메모리만 본다. 앱이 아직 놓지 않은 자바의 쓰레기도 여기 있다.
app_memory() {
    reached "$1"
    touch_app
    local app
    app=$(phone shell pidof mailbox.app | tr -d '\r')
    phone exec-out "CLASSPATH=\$(pm path mailbox.app.test | cut -d: -f2) app_process /system/bin mailbox.app.MemoryDump $app 2>/data/local/tmp/memory-dump" >"$out/app.mem"
    phone exec-out 'cat /data/local/tmp/memory-dump; rm -f /data/local/tmp/memory-dump' | tr -d '\r' | sed "s/^/$1 /" | tee -a "$out/read"
    search "$out/app.mem" "$1"
    rm "$out/app.mem"
    grep -q '^'"$1"' control whole=[1-9]' "$out/$1" || { echo "무효: 앱이 들고 있는 글을 찾지 못했다"; exit 2; }
}
# 화면을 꺼서 잠근 뒤 폰의 메모리 전체를 본다.
lock() {
    local app ram seen
    app=$(phone shell pidof mailbox.app | tr -d '\r')
    phone shell input keyevent KEYCODE_POWER
    for _ in $(seq 100); do [[ $(phone shell "[ -d /proc/$app ] && echo 1" | tr -d '\r') == 1 ]] || break; sleep 0.1; done
    [[ $(phone shell "[ -d /proc/$app ] && echo 1" | tr -d '\r') != 1 ]] || { echo "화면을 껐는데 앱이 끝나지 않았다"; exit 1; }
    phone emu avd snapshot save "$1" >/dev/null
    for ram in "$avd/snapshots/$1"/ram.img "$avd/snapshots/$1"/ram.bin; do [[ -s $ram ]] && break; done
    search "$ram" "$1"
    seen=$(java -cp "server/*" mailbox.harness.NeedleSearchKt "$out/canaries" "$ram" 2>/dev/null | sed -n 's/.*canary-live=[0-9]*\/[0-9]*(\([0-9]*\)).*/\1/p')
    phone emu avd snapshot delete "$1" >/dev/null
    [[ $seen -ge $((CANARY_PAGES * 4)) ]] || { echo "무효: 메모리에 있는 가짜 글 $((CANARY_PAGES * 4))조각 가운데 $seen 조각만 찾았다"; exit 2; }
}

start join -e invite "$(sed -n 1p "$out/invites")"
echo "== 비밀번호를 정하는 화면에서 친 직후"
app_memory join
go join
echo "== 바꾸는 화면에서 친 직후"
app_memory change
go change
echo "== 바꾼 뒤"
app_memory changed
echo "== 잠근 뒤 폰의 메모리 전체"
lock locked-changed
phone shell setprop debug.mailbox.forensic 0
wake
start unlock
echo "== 잠금 화면에서 친 직후"
app_memory unlock
go unlock
echo "== 연 뒤"
app_memory opened
echo "== 잠근 뒤 폰의 메모리 전체"
lock locked-opened
! grep -Eq ' decoy .*=[1-9]' "$out/counts" || { echo "무효: 치지 않은 글이 나왔다"; exit 2; }
echo "쟀다"
