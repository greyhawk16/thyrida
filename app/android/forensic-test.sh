#!/bin/bash
# 에뮬레이터에서 진짜 앱으로 1:1과 방에서 대화하고 잠근 뒤, 메모리와 저장장치 전체에서 대화, 비밀번호, 열쇠를 찾는다.
# `./gradlew :app:android:phoneTestKit`이 만든 폴더 안에서 실행한다. adb와 JDK 21 이상이 필요하다.
# 에뮬레이터: `adb root`가 되는 google_apis 이미지만 쓴다.
#   ./forensic-test.sh <emulator-포트> <AVD 폴더(.avd)> [결과 폴더] [앱 APK]
# 실제 폰: 아무 데이터도 없는 시험용 폰만 쓴다. `adb root`나 Magisk의 su가 되어야 하고, 메모리는 LEMON(github.com/eurecom-s3/lemon)으로 뜬다.
#   LEMON=./lemon.core.aarch64 TEST_PHONE=<시리얼> ./forensic-test.sh <시리얼> - [결과 폴더] [앱 APK]
#   덤프 하나가 RAM 크기만 하다. 찾고 나면 지운다. 에뮬레이터에서도 LEMON을 주면 스냅샷 대신 그것으로 뜬다.
# END='am force-stop mailbox.app'처럼 주면 화면을 끄는 대신 그 명령으로 앱을 끝낸다. 지우지 못하고 끝났을 때 얼마나 남는지 볼 때 쓴다.
# DELETE=room처럼 주면 열린 메모리를 뜬 뒤 그것을 지우고, 앱이 스스로 잠그는지와 남는 것을 본다.
#   room 방에서 나가기, gone-room 내보내진 방 지우기, chat 대화 지우기, contact 연락처 지우기, burn 지우고 사라지는 메시지 켜기
#   burn-keep 남겨 두고 켜기, handover 방장을 넘기고 나가기: 이 둘은 잠기면 실패다.
set -euo pipefail
device=$1
avd=$([[ $2 == - ]] || cd "$2" && pwd)
lemon=${LEMON:+$(cd "$(dirname "$LEMON")" && pwd)/$(basename "$LEMON")}
out=${3:-$(mktemp -d)}
apk=${4:-app.apk}
mkdir -p "$out"
out=$(cd "$out" && pwd)
cd "$(dirname "$0")"
PORT=18084
DUMP_PORT=18085
phone() { adb -s "$device" "$@"; }
# 폰에서 root로 돌린다. 순정 빌드에서는 adbd가 root가 되지 않아 su를 거친다.
su=
root() { phone exec-out "${su:+su -c }$([[ -n $su ]] && printf %q "$1" || printf %s "$1")"; }
if [[ $device != emulator-* ]]; then
    [[ ${TEST_PHONE:-} == "$device" ]] || { echo "실제 폰이다. 비어 있는 시험용 폰이 맞으면 TEST_PHONE=$device 를 준다"; exit 1; }
    [[ -n $lemon && $2 == - ]] || { echo "실제 폰에는 LEMON을 주고 AVD 폴더 자리에 -를 쓴다"; exit 1; }
    # 덤프에는 폰의 모든 것이 담기고, 이 시험은 앱을 지우고 다시 깐다.
    accounts=$(phone shell dumpsys account | tr -d '\r')
    grep -q 'Accounts: 0' <<<"$accounts" && ! grep -Eq 'Accounts: [1-9]' <<<"$accounts" || { echo "계정이 있는 폰이다"; exit 1; }
    ! phone shell getprop gsm.sim.state | grep -Eq 'LOADED|READY|PIN|PUK' || { echo "유심이 있는 폰이다"; exit 1; }
    packages=$(phone shell pm list packages mailbox.app | tr -d '\r')
    ! grep -qx package:mailbox.app <<<"$packages" || grep -qx package:mailbox.app.test <<<"$packages" ||
        { echo "이 시험이 깔지 않은 메신저가 있다"; exit 1; }
fi
search() {
    cat "$out/needles" "$out/canaries" >"$out/all-needles"
    java -cp "server/*" mailbox.harness.NeedleSearchKt "$out/all-needles" "$@"
}

phone root >/dev/null 2>&1 || true
phone wait-for-device
if [[ $(phone shell id -u | tr -d '\r') != 0 ]]; then
    su=1
    [[ $(root 'id -u' | tr -d '\r') == 0 ]] || { echo "root가 되지 않는다"; exit 1; }
fi
# 압축된 스왑에 들어간 메모리는 검색에 걸리지 않는다.
# SWAP=1이면 켜 두고 스왑 장치도 따로 읽는다. 커널이 놓아준 압축된 조각은 찾지 못하므로, 나오지 않았다고 없는 것은 아니다.
[[ -n ${SWAP:-} ]] || root 'for z in $(tail -n +2 /proc/swaps | cut -d" " -f1); do swapoff $z; done; tail -n +2 /proc/swaps'
phone shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; svc power stayon true'
# 순정 안드로이드에서는 구글 플레이가 adb로 까는 앱을 막고 물을 수 있다.
phone shell settings put global verifier_verify_adb_installs 0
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
# 가짜 글을 든 프로세스 둘을 먼저 띄운다. 하나는 끝까지 살아 있고, 하나는 앱이 끝나기 직전에 죽인다.
# 앱이 끝난 뒤에 띄우면 새로 받는 메모리가 앱이 놓아준 페이지를 덮는다.
CANARY_PAGES=256
: >"$out/canaries"
canary() {
    local text command
    text=$(openssl rand -hex 16)
    echo "canary-$1 $(printf %s "$text" | xxd -p | tr -d '\n')" >>"$out/canaries"
    command="CLASSPATH=\$(pm path mailbox.app.test | cut -d: -f2) app_process /system/bin mailbox.app.Canary $CANARY_PAGES"
    # exec-out은 표준 입력을 폰에 넘기지 않는다.
    echo "$text" | phone shell "${su:+su -c }$([[ -n $su ]] && printf %q "$command" || printf %s "$command")" >"$out/canary-$1" 2>&1 &
    for _ in $(seq 100); do grep -q '^ready' "$out/canary-$1" && return; sleep 0.1; done
    cat "$out/canary-$1"
    return 1
}
canary_pid() { sed -n 's/^ready \([0-9]*\).*/\1/p' "$out/canary-$1" 2>/dev/null; }
finish() {
    kill "$robot" 2>/dev/null || true
    for name in live dead; do [[ -z $(canary_pid $name) ]] || root "kill -9 $(canary_pid $name)" >/dev/null 2>&1 || true; done
    [[ -z $lemon ]] || root 'rm -f /data/local/tmp/lemon' || true
}
trap finish EXIT
canary live
canary dead
if [[ -n $lemon ]]; then
    phone push "$lemon" /data/local/tmp/lemon >/dev/null
    root 'chmod 700 /data/local/tmp/lemon'
fi
for _ in $(seq 200); do [[ -s $out/invites ]] && break; sleep 0.1; done
[[ -s $out/invites ]] || { cat "$out/robot.log"; exit 1; }

phone shell am instrument -w -r -e class mailbox.app.ForensicTest -e forensic 1 ${DELETE:+-e delete $DELETE} -e invite "$(sed -n 1p "$out/invites")" \
    -e friend "$(sed -n 2p "$out/invites")" mailbox.app.test/androidx.test.runner.AndroidJUnitRunner >"$out/result" 2>&1 &
for _ in $(seq 380); do grep -q 'stage=ready' "$out/result" && break; sleep 1; done
grep -q 'stage=ready' "$out/result" || { cat "$out/result" "$out/robot.log"; exit 1; }

# 폰의 메모리 전체를 떠서 찾는다. LEMON의 덤프를 폰에 쓰면 찾으려는 페이지를 덮으므로 바로 이 컴퓨터로 보낸다.
# 스냅샷은 한순간이지만 LEMON은 폰이 도는 동안 훑으므로, 그 사이에 옮겨 간 것은 놓칠 수 있다.
memory() {
    local ram="$out/$1.ram" receiver total size
    if [[ -n $lemon ]]; then
        nc -l "$DUMP_PORT" >"$ram" </dev/null &
        receiver=$!
        sleep 1
        phone reverse "tcp:$DUMP_PORT" "tcp:$DUMP_PORT" >/dev/null
        root "/data/local/tmp/lemon -n 127.0.0.1 -p $DUMP_PORT 2>&1; echo exit \$?" >"$out/$1.lemon" || true
        if ! grep -q '^exit 0' "$out/$1.lemon"; then
            kill "$receiver" 2>/dev/null || true
            tail -c 2000 "$out/$1.lemon"
            echo "메모리를 뜨지 못했다"
            exit 1
        fi
        wait "$receiver"
        total=$(phone shell cat /proc/meminfo | awk '/^MemTotal/ {print $2 * 1024}')
        size=$(wc -c <"$ram")
        [[ $size -ge $total ]] || { echo "덤프가 메모리보다 작다: $size / $total"; exit 1; }
    else
        phone emu avd snapshot save "$1" >/dev/null
        for ram in "$avd/snapshots/$1"/ram.img "$avd/snapshots/$1"/ram.bin; do [[ -s $ram ]] && break; done
    fi
    search "$ram" 2>"$out/$1.where" | tee "$out/$1"
    if [[ -n $lemon ]]; then rm "$ram"; else phone emu avd snapshot delete "$1" >/dev/null; fi
    # 살아 있는 프로세스가 든 가짜 글의 네 조각이 페이지마다 다 나와야 메모리를 빠짐없이 본 것이다.
    local seen
    seen=$(sed -n 's/.*canary-live=[0-9]*\/[0-9]*(\([0-9]*\)).*/\1/p' "$out/$1")
    [[ $seen -ge $((CANARY_PAGES * 4)) ]] || { echo "무효: 메모리에 있는 가짜 글 $((CANARY_PAGES * 4))조각 가운데 $seen 조각만 찾았다"; exit 2; }
    # SWAP=1이면 압축된 스왑도 본다. 이 장치를 읽으면 커널이 풀어서 준다. 이미 놓아준 칸은 0으로 나온다.
    [[ -z ${SWAP:-} || $1 == open ]] || for zram in $(phone shell 'tail -n +2 /proc/swaps' | tr -d '\r' | cut -d' ' -f1); do
        root "cat $zram" | search - 2>"$out/$1.swap.where" | tee "$out/$1.swap"
    done
}

echo "== 대화를 열어 둔 상태의 메모리 (여기서는 나와야 검색이 되는 것이다)"
memory open
echo "== 알림 프로세스의 메모리"
alert=$(phone shell pidof mailbox.app:alert | tr -d '\r' || true)
[[ -n $alert ]] || { echo "알림 프로세스가 없다"; exit 1; }
root "CLASSPATH=\$(pm path mailbox.app.test | cut -d: -f2) app_process /system/bin mailbox.app.MemoryDump $alert 2>/data/local/tmp/memory-dump" >"$out/alert.mem"
root 'cat /data/local/tmp/memory-dump; rm -f /data/local/tmp/memory-dump' | tr -d '\r' | tee "$out/alert.read"
grep -qx 'read [0-9]* failed 0' "$out/alert.read" || { echo "알림 프로세스의 메모리를 다 읽지 못했다"; exit 1; }
[[ $(wc -c <"$out/alert.mem") -gt 10000000 ]] || { echo "알림 프로세스의 메모리를 읽지 못했다"; exit 1; }
search "$out/alert.mem" 2>"$out/alert.where" | tee "$out/alert"
rm "$out/alert.mem"
# 앱은 자기 이름까지 지우므로 pidof로는 지우는 도중에 이미 끝난 것처럼 보인다. 번호로 기다린다.
app=$(phone shell pidof mailbox.app | tr -d '\r' || true)
[[ -n $app ]] || { echo "앱이 잠그기 전에 끝났다"; exit 1; }
echo "== 압축된 스왑으로 옮겨진 앱의 메모리: $(root "grep VmSwap /proc/$app/status" | tr -d '\r')"
alive() { [[ $(root "[ -d /proc/$app ] && echo 1" | tr -d '\r') == 1 ]]; }
root "kill -9 $(canary_pid dead)"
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
root 'sync; tar -cf - /data /metadata /cache 2>/dev/null; true' | search - 2>"$out/files.where" | tee "$out/files"
echo "== 시스템 기록과 상태"
root 'logcat -b all -d; dumpsys 2>/dev/null; cat /sys/fs/pstore/* 2>/dev/null; true' | search - 2>"$out/logs.where" | tee "$out/logs"
sleep 60
echo "== 잠그고 1분이 지난 메모리"
memory later

found() { sed -E 's/canary-[a-z]+=[^ ]*//g' "$out/$1" | grep -Eq '=[1-9][0-9]*/'; }
grep -Eq 'normal-received=[1-9]' "$out/open" && grep -Eq 'photo-received=[1-9]' "$out/open" &&
    grep -Eq 'room-received=[1-9]' "$out/open" && grep -Eq 'room-sign-key=[1-9]' "$out/open" &&
    grep -Eq 'left-received=[1-9]' "$out/open" || { echo "검색이 제대로 되지 않는다"; exit 1; }
failed=$unlocked
for step in alert locked later files logs ${SWAP:+locked.swap later.swap}; do if found "$step"; then echo "실패: $step 에서 나왔다. 자리는 $out/$step.where"; failed=1; fi; done
[[ $failed == 0 ]] && echo "통과"
exit $failed
