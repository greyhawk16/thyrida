#!/bin/bash
# 폰 한 대에서 ChipLockTest를 단계대로 돌린다. 가운데에서 폰을 껐다 켜기를 기다린다. 시험용 앱 둘을 깔고, 끝나면 이 스크립트가 깐 것만 지운다.
#   ./chip-test.sh <adb 시리얼> <결과 폴더>   에뮬레이터는 스스로 껐다 켜고, 실제 폰은 사람이 껐다 켜고 잠금을 풀 때까지 20분 기다린다
set -euo pipefail
phone=$1 out=$2
mkdir -p "$out"; out=$(cd "$out" && pwd); cd "$(dirname "$0")"
PORT=18080
a() { adb -s "$phone" "$@"; }
[[ $(a get-state) == device ]] || exit 1
[[ $phone == emulator-* || $(a shell getprop ro.product.model | tr -d '\r') == SM-A376N ]] || { echo "A37도 에뮬레이터도 아니다"; exit 1; }
packages=$(a shell pm list packages | tr -d '\r')
[[ -n $packages ]] || { echo "깔린 앱을 읽지 못했다"; exit 1; }
for app in mailbox.app mailbox.app.test; do
    ! grep -qx "package:$app" <<<"$packages" || { echo "$app 이 이미 깔려 있다. 건드리지 않고 멈춘다"; exit 3; }
    # 보안 폴더 같은 다른 사용자 쪽에만 깔린 것도 여기 나온다.
    ! a shell dumpsys package "$app" | grep -q "Package \[$app\]" || { echo "$app 이 다른 사용자 쪽에 깔려 있다. 건드리지 않고 멈춘다"; exit 3; }
done
installed=() server= reversed=
clean_up() {
    local left
    [[ -z $server ]] || kill "$server" 2>/dev/null || true
    # 껐다 켠 뒤에는 adb가 잠깐 끊길 수 있다.
    for _ in $(seq 60); do [[ $(a get-state 2>/dev/null) == device ]] && break; sleep 2; done
    [[ -z $reversed ]] || a reverse --remove "tcp:$PORT" 2>/dev/null || true
    for app in ${installed[@]+"${installed[@]}"}; do a uninstall "$app" || true; done
    left=$(a shell pm list packages 2>/dev/null | tr -d '\r') || left=
    if [[ -z $left ]]; then
        echo "폰에 닿지 못해 시험용 앱이 남았는지 모른다. 직접 지운다: ${installed[*]-}"
    else
        echo "남은 시험용 앱: $(grep -xE 'package:mailbox\.app(\.test)?' <<<"$left" || echo 없음)"
    fi
}
trap clean_up EXIT
rm -rf "$out/server" "$out/invites"
java -cp "server/*" mailbox.harness.TrialServerKt "$out/server" "$PORT" "$out/invites" >"$out/log" 2>&1 &
server=$!
for _ in $(seq 100); do [[ -s $out/invites ]] && break; sleep 0.1; done
[[ -s $out/invites ]] || { cat "$out/log"; exit 1; }
# adb는 말하지 않으면 덮어쓴다. -R은 이미 있으면 실패하게 한다.
a install -R -t --user 0 app.apk; installed+=(mailbox.app)
a install -R -t --user 0 test.apk; installed+=(mailbox.app.test)
a reverse "tcp:$PORT" "tcp:$PORT"; reversed=1
invites=$(head -1 "$out/invites")
: >"$out/result"
step() {
    echo "== $1" | tee -a "$out/result"
    a shell am instrument -w -r -e class mailbox.app.ChipLockTest -e phase "$1" -e invites "$invites" \
        mailbox.app.test/androidx.test.runner.AndroidJUnitRunner >"$out/step" 2>&1 || true
    cat "$out/step" >>"$out/result"
    grep -E 'result=|stack=|^OK|^FAILURES|INSTRUMENTATION_(RESULT|FAILED|ABORTED)|Process crashed' "$out/step" || true
}
passed() { grep -q '^OK (1 test)' "$out/step" || { cat "$out/step"; echo "실패: $1"; step clean; exit 1; }; }
step first; passed first
# 앱이 스스로 죽는 단계다. 통과가 아니라 죽는 것이 맞다.
for at in before after; do step "$at"; ! grep -q '^OK' "$out/step" || { echo "죽지 않았다"; step clean; exit 1; }; done
step resume; passed resume
step again; passed again
boot() { a shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r'; }
was=$(boot)
[[ -n $was ]]
echo "지금 폰을 껐다 켜고 잠금을 풀면 된다"
[[ $phone != emulator-* ]] || a reboot
now=$was
for _ in $(seq 600); do
    now=$(boot || true)
    [[ -n $now && $now != "$was" && $(a shell getprop sys.boot_completed 2>/dev/null | tr -d '\r') == 1 ]] && [[ $(a shell dumpsys user 2>/dev/null) == *RUNNING_UNLOCKED* ]] && break
    sleep 2
done
if [[ -n $now && $now != "$was" ]]; then
    # 막 켜진 폰은 adb가 한 번 더 끊겼다 붙을 수 있다.
    sleep 20
    a wait-for-device
    a reverse "tcp:$PORT" "tcp:$PORT"
    step again; passed "껐다 켠 뒤"
else
    echo "20분 안에 껐다 켜지 않았다. 이 단계는 확인하지 않음"
fi
step clean; passed clean
echo "끝"
