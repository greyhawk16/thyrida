#!/bin/bash
# 잠글 때의 마지막 덮기를 방법마다 견준다. flush_lab.c의 머리말을 본다. 앱은 깔지 않는다.
#   ./flush-lab.sh <emulator-포트> <AVD 폴더(.avd)> <결과 폴더> [회차 수] [방법...]
# 회차마다 빈 메모리를 표식으로 채우고 덮은 뒤, 스냅샷에 남은 표식 페이지를 센다. 채운 것에 견준 비율이 덮기가 닿지 못한 몫이다.
# 방법의 순서를 바퀴마다 돌려, 폰의 상태가 변하는 것이 한 방법에만 유리하지 않게 한다. 도중에 끊긴 회차도 스냅샷을 떠서 센다.
# TIGHT=160처럼 주면 파일 캐시를 채우고 다른 프로세스가 메모리를 쥐게 해, 빈 메모리가 그만큼(MB)인 데서 덮는다. 진짜 앱이 잠글 때와 비슷하다.
set -euo pipefail
device=$1
avd=$(cd "$2" && pwd)
mkdir -p "$3"
out=$(cd "$3" && pwd)
rounds=${4:-10}
ways=("${@:5}")
[[ ${#ways[@]} -gt 0 ]] || ways=(none now twice huge mix)
[[ $device == emulator-* ]] || { echo "에뮬레이터에서만 돌린다"; exit 1; }
cd "$(dirname "$0")"
phone() { adb -s "$device" "$@"; }
phone root >/dev/null 2>&1 || true
phone wait-for-device
phone shell 'for z in $(tail -n +2 /proc/swaps | cut -d" " -f1); do swapoff $z; done'
phone push flush_lab /data/local/tmp/flush_lab >/dev/null
phone shell chmod 755 /data/local/tmp/flush_lab
trap 'phone shell rm -f /data/local/tmp/flush_lab' EXIT
# 번호, 중요도, 이름. 이름이 없는 것은 커널 스레드다.
processes() {
    phone shell 'for p in /proc/[0-9]*; do n=$(tr "\0" " " <$p/cmdline 2>/dev/null); [ -n "$n" ] && echo "${p#/proc/} $(cat $p/oom_score_adj 2>/dev/null) ${n%% *}"; done; true' |
        tr -d '\r' | grep -v flush_lab | sort
}
for ((round = 0; round < rounds; round++)); do
    for ((k = 0; k < ${#ways[@]}; k++)); do
        way=${ways[$(((round + k) % ${#ways[@]}))]}
        mark=$(openssl rand -hex 8)
        name="r$(printf %02d "$round")-$way"
        if [[ -n ${TIGHT:-} ]]; then
            phone shell 'find /system /product /system_ext /vendor /apex -type f -size +64k 2>/dev/null | head -4000 | xargs cat >/dev/null 2>&1; true'
            # 표식으로 채울 몫은 TIGHT에 들어 있다. 채운 프로세스가 죽으면 그만큼이 빈 메모리로 돌아온다.
            phone shell "/data/local/tmp/flush_lab hold $TIGHT" 2>&1 | tr -d '\r' >"$out/$name.hold" &
            for _ in $(seq 300); do grep -q '^holding' "$out/$name.hold" && break; sleep 0.1; done
            grep -q '^holding' "$out/$name.hold" || { echo "$name 메모리를 쥐지 못했다: $(cat "$out/$name.hold")" | tee -a "$out/summary"; exit 1; }
        fi
        # 조금 남겨 두지 않으면 채우는 동안 다른 앱이 죽는다.
        free=$(phone shell cat /proc/meminfo | awk '/^MemFree/ {print int($2 / 1024)}')
        keep=$([[ -n ${TIGHT:-} ]] && echo 60 || echo 200)
        phone shell "/data/local/tmp/flush_lab fill $mark $((free - keep))" 2>&1 | tr -d '\r' >"$out/$name.log" || true
        sleep 3
        processes >"$out/$name.before"
        phone shell "/data/local/tmp/flush_lab $way $(openssl rand -hex 8) 50 1; echo exit \$?" 2>&1 | tr -d '\r' >>"$out/$name.log" || echo "adb $?" >>"$out/$name.log"
        phone wait-for-device
        [[ -z ${TIGHT:-} ]] || phone shell "grep -E 'MemFree|^Cached' /proc/meminfo; [ -d /proc/$(sed -n 's/.* pid //p' "$out/$name.hold") ] && echo hold alive" | tr -d '\r' >>"$out/$name.hold" || true
        phone emu avd snapshot save lab >/dev/null
        for ram in "$avd/snapshots/lab"/ram.img "$avd/snapshots/lab"/ram.bin; do [[ -s $ram ]] && break; done
        left=$(python3 -I -c '
import mmap, re, sys
with open(sys.argv[1], "rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as m:
    print("left", sum(1 for _ in re.finditer(sys.argv[2].encode() + b"HEAD", m)))
' "$ram" "$mark")
        phone emu avd snapshot delete lab >/dev/null
        [[ -z ${TIGHT:-} ]] || phone shell "kill -9 $(sed -n 's/.* pid //p' "$out/$name.hold")" || true
        processes >"$out/$name.after"
        join -v 1 "$out/$name.before" "$out/$name.after" >"$out/$name.gone"
        whole=yes
        # 다 덮은 뒤에는 스스로 SIGKILL로 끝나므로 137이 맞다. way 줄이 없으면 도중에 끊긴 것이다.
        if ! grep -q "^way $way " "$out/$name.log"; then
            whole=no
            phone shell 'dmesg | tail -300; logcat -b all -d -t 2000' >"$out/$name.why" 2>&1 || true
        fi
        echo "$name whole $whole $(tr '\n' ' ' <"$out/$name.log")$left gone $(wc -l <"$out/$name.gone" | tr -d ' ') gone_visible $(awk '$2 <= 200' "$out/$name.gone" | wc -l | tr -d ' ')" | tee -a "$out/summary"
    done
done
