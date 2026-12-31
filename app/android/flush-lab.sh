#!/bin/bash
# 잠글 때의 마지막 덮기를 방법마다 견준다. flush_lab.c의 머리말을 본다. 앱은 깔지 않는다.
#   ./flush-lab.sh <emulator-포트> <AVD 폴더(.avd)> <결과 폴더> [회차 수] [방법...]
# 회차마다 방법의 순서를 돌려, 폰의 상태가 변하는 것이 한 방법에만 유리하지 않게 한다.
set -euo pipefail
device=$1
avd=$(cd "$2" && pwd)
mkdir -p "$3"
out=$(cd "$3" && pwd)
rounds=${4:-10}
ways=("${@:5}")
[[ ${#ways[@]} -gt 0 ]] || ways=(none now twice huge hugeonly)
[[ $device == emulator-* ]] || { echo "에뮬레이터에서만 돌린다"; exit 1; }
cd "$(dirname "$0")"
phone() { adb -s "$device" "$@"; }
phone root >/dev/null 2>&1 || true
phone wait-for-device
phone shell 'for z in $(tail -n +2 /proc/swaps | cut -d" " -f1); do swapoff $z; done'
phone push flush_lab /data/local/tmp/flush_lab >/dev/null
phone shell chmod 755 /data/local/tmp/flush_lab
trap 'phone shell rm -f /data/local/tmp/flush_lab' EXIT
pids() { phone shell 'ls /proc' | tr -d '\r' | grep -E '^[0-9]+$' | sort; }
for ((round = 0; round < rounds; round++)); do
    for ((k = 0; k < ${#ways[@]}; k++)); do
        way=${ways[$(((round + k) % ${#ways[@]}))]}
        mark=$(openssl rand -hex 8)
        name="r$(printf %02d "$round")-$way"
        pids >"$out/$name.pids"
        phone shell "/data/local/tmp/flush_lab $way $mark 200 5" 2>&1 | tr -d '\r' >"$out/$name.log" || true
        grep -q "^way $way " "$out/$name.log" || { echo "$name 끝까지 돌지 못했다: $(cat "$out/$name.log")" | tee -a "$out/summary"; continue; }
        phone emu avd snapshot save lab >/dev/null
        for ram in "$avd/snapshots/lab"/ram.img "$avd/snapshots/lab"/ram.bin; do [[ -s $ram ]] && break; done
        # 옮겨진 페이지 하나에 옛 자리가 둘 이상일 수 있어, 자리의 수와 서로 다른 페이지의 수를 함께 적는다.
        left=$(python3 -I -c '
import mmap, re, sys
with open(sys.argv[1], "rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as m:
    mark = sys.argv[2].encode()
    head = [x.group(1) for x in re.finditer(mark + b"HEAD([0-9a-f]{8})", m)]
    body = sum(1 for _ in re.finditer(mark + b"BODY", m))
    print("left", len(head), "distinct", len(set(head)), "body", body)
' "$ram" "$mark")
        phone emu avd snapshot delete lab >/dev/null
        killed=$(pids | comm -13 - "$out/$name.pids" | wc -l | tr -d ' ')
        echo "$name $(tr '\n' ' ' <"$out/$name.log")$left gone_processes $killed" | tee -a "$out/summary"
    done
done
