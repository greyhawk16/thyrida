#!/bin/bash
# 에뮬레이터에서 진짜 앱으로 1:1과 방에서 대화하고 잠근 뒤, 메모리와 저장장치 전체에서 대화, 비밀번호, 열쇠를 찾는다.
# `./gradlew :app:android:phoneTestKit`이 만든 폴더 안에서 실행한다. adb와 JDK 21 이상이 필요하다.
# `adb root`가 되는 에뮬레이터(google_apis 이미지)만 쓴다. 실제 폰은 쓰지 않는다.
# 사용법: ./forensic-test.sh <emulator-포트> <AVD 폴더(.avd)> [결과 폴더] [앱 APK]
# END='am force-stop mailbox.app'처럼 주면 화면을 끄는 대신 그 명령으로 앱을 끝낸다. 지우지 못하고 끝났을 때 얼마나 남는지 볼 때 쓴다.
# DELETE=room처럼 주면 열린 메모리를 뜬 뒤 그것을 지우고, 앱이 스스로 잠그는지와 남는 것을 본다.
#   room 방에서 나가기, gone-room 내보내진 방 지우기, chat 대화 지우기, contact 연락처 지우기, burn 지우고 사라지는 메시지 켜기
#   burn-keep 남겨 두고 켜기, handover 방장을 넘기고 나가기: 이 둘은 잠기면 실패다.
set -euo pipefail
device=$1
avd=$(cd "$2" && pwd)
out=${3:-$(mktemp -d)}
apk=${4:-app.apk}
mkdir -p "$out"
out=$(cd "$out" && pwd)
cd "$(dirname "$0")"
PORT=18084
[[ $device == emulator-* ]] || { echo "에뮬레이터에서만 돌린다"; exit 1; }
phone() { adb -s "$device" "$@"; }
search() { java -cp "server/*" mailbox.harness.NeedleSearchKt "$out/needles" "$@"; }

phone root >/dev/null
phone wait-for-device
[[ $(phone shell id -u | tr -d '\r') == 0 ]] || { echo "adb root가 안 되는 이미지다"; exit 1; }
# 압축된 스왑에 들어간 메모리는 검색에 걸리지 않는다.
# SWAP=1이면 켜 둔다. 그때는 압축되지 않고 남은 조각만 찾으므로, 나오지 않았다고 없는 것은 아니다.
[[ -n ${SWAP:-} ]] || phone shell 'for z in $(tail -n +2 /proc/swaps | cut -d" " -f1); do swapoff $z; done; tail -n +2 /proc/swaps'
phone shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; svc power stayon true'
phone uninstall mailbox.app >/dev/null 2>&1 || true
phone install -r -t "$apk"
phone install -r -t test.apk
# 가로에서는 앱 키보드가 대화를 다 가려 시험이 사진을 찾지 못한다.
phone shell 'settings put system accelerometer_rotation 0; settings put system user_rotation 0'
# 권한 창이 뜨면 앱 화면을 누를 수 없다.
phone shell pm grant mailbox.app android.permission.CAMERA
phone shell setprop debug.mailbox.forensic 0
phone shell pm grant mailbox.app android.permission.POST_NOTIFICATIONS
phone reverse "tcp:$PORT" "tcp:$PORT"

rm -rf "$out/robot" "$out/needles" "$out/invites" "$out/result"
: >"$out/needles"
java -cp "server/*" mailbox.harness.ForensicRobotKt "$out/robot" "$PORT" "$out/invites" "$out/needles" >"$out/robot.log" 2>&1 &
robot=$!
trap 'kill "$robot" 2>/dev/null || true' EXIT
for _ in $(seq 200); do [[ -s $out/invites ]] && break; sleep 0.1; done
[[ -s $out/invites ]] || { cat "$out/robot.log"; exit 1; }

phone shell am instrument -w -r -e class mailbox.app.ForensicTest -e forensic 1 ${DELETE:+-e delete $DELETE} -e invite "$(sed -n 1p "$out/invites")" \
    -e friend "$(sed -n 2p "$out/invites")" mailbox.app.test/androidx.test.runner.AndroidJUnitRunner >"$out/result" 2>&1 &
for _ in $(seq 380); do grep -q 'stage=ready' "$out/result" && break; sleep 1; done
grep -q 'stage=ready' "$out/result" || { cat "$out/result" "$out/robot.log"; exit 1; }

# 가상 폰의 메모리 전체를 떠서 찾는다.
memory() {
    phone emu avd snapshot save "$1" >/dev/null
    local ram
    for ram in "$avd/snapshots/$1"/ram.img "$avd/snapshots/$1"/ram.bin; do [[ -s $ram ]] && break; done
    search "$ram" 2>"$out/$1.where" | tee "$out/$1"
    phone emu avd snapshot delete "$1" >/dev/null
}

echo "== 대화를 열어 둔 상태의 메모리 (여기서는 나와야 검색이 되는 것이다)"
memory open
echo "== 알림 프로세스의 메모리"
alert=$(phone shell pidof mailbox.app:alert | tr -d '\r' || true)
[[ -n $alert ]] || { echo "알림 프로세스가 없다"; exit 1; }
phone exec-out "CLASSPATH=\$(pm path mailbox.app.test | cut -d: -f2) app_process /system/bin mailbox.app.MemoryDump $alert 2>/data/local/tmp/memory-dump" >"$out/alert.mem"
phone shell 'cat /data/local/tmp/memory-dump; rm -f /data/local/tmp/memory-dump' | tr -d '\r' | tee "$out/alert.read"
grep -qx 'read [0-9]* failed 0' "$out/alert.read" || { echo "알림 프로세스의 메모리를 다 읽지 못했다"; exit 1; }
[[ $(wc -c <"$out/alert.mem") -gt 10000000 ]] || { echo "알림 프로세스의 메모리를 읽지 못했다"; exit 1; }
search "$out/alert.mem" 2>"$out/alert.where" | tee "$out/alert"
rm "$out/alert.mem"
# 앱은 자기 이름까지 지우므로 pidof로는 지우는 도중에 이미 끝난 것처럼 보인다. 번호로 기다린다.
app=$(phone shell pidof mailbox.app | tr -d '\r' || true)
[[ -n $app ]] || { echo "앱이 잠그기 전에 끝났다"; exit 1; }
echo "== 압축된 스왑으로 옮겨진 앱의 메모리: $(phone shell "grep VmSwap /proc/$app/status" | tr -d '\r')"
alive() { [[ $(phone shell "[ -d /proc/$app ] && echo 1" | tr -d '\r') == 1 ]]; }
unlocked=0
if [[ -n ${DELETE:-} ]]; then
    phone shell setprop debug.mailbox.forensic 1
    began=$(date +%s)
    for _ in $(seq 150); do alive || break; sleep 0.1; done
    if alive; then echo "== 지운 뒤 $(($(date +%s) - began))초가 지나도 앱이 열려 있다"; else echo "== 지운 뒤 $(($(date +%s) - began))초 안에 앱이 스스로 끝났다"; fi
    case $DELETE in
        burn-keep | handover) alive || { echo "실패: 잠기면 안 되는데 잠겼다"; unlocked=1; } ;;
        *) ! alive || { echo "실패: 지웠는데 잠기지 않았다"; unlocked=1; } ;;
    esac
fi
! alive || phone shell "${END:-input keyevent KEYCODE_POWER}"
for _ in $(seq 100); do alive || break; sleep 0.1; done
! alive || { echo "화면을 껐는데 앱이 끝나지 않았다"; exit 1; }
echo "== 잠근 직후의 메모리"
memory locked
echo "== 저장장치의 모든 파일"
phone exec-out 'sync; tar -cf - /data /metadata /cache 2>/dev/null; true' | search - 2>"$out/files.where" | tee "$out/files"
echo "== 시스템 기록과 상태"
phone exec-out 'logcat -b all -d; dumpsys 2>/dev/null; true' | search - 2>"$out/logs.where" | tee "$out/logs"
sleep 60
echo "== 잠그고 1분이 지난 메모리"
memory later

found() { grep -Eq '=[1-9][0-9]*/' "$out/$1"; }
grep -Eq 'normal-received=[1-9]' "$out/open" && grep -Eq 'photo-received=[1-9]' "$out/open" &&
    grep -Eq 'room-received=[1-9]' "$out/open" && grep -Eq 'room-sign-key=[1-9]' "$out/open" &&
    grep -Eq 'left-received=[1-9]' "$out/open" || { echo "검색이 제대로 되지 않는다"; exit 1; }
failed=$unlocked
for step in alert locked later files logs; do if found "$step"; then echo "실패: $step 에서 나왔다. 자리는 $out/$step.where"; failed=1; fi; done
[[ $failed == 0 ]] && echo "통과"
exit $failed
