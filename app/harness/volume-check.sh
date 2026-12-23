#!/bin/bash
# 새 ext4 볼륨에서 서버를 쓰고 파기한 뒤, 볼륨 전체(빈 공간과 저널 포함)에서 지운 값을 찾는다.
# Linux의 root 권한이 필요하다. 사용법: sudo app/harness/volume-check.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
./gradlew -q :app:harness:classes
cp_=$(./gradlew -q :app:harness:printClasspath | tail -1)

work=$(mktemp -d)
trap 'mountpoint -q "$work/mnt" && umount "$work/mnt"; rm -rf "$work"' EXIT
truncate -s 48M "$work/disk.img"
mkfs.ext4 -q "$work/disk.img"
mkdir "$work/mnt"
touch "$work/secrets"

trial() {
    mount -o loop "$work/disk.img" "$work/mnt"
    java -cp "$cp_" mailbox.harness.VolumeTrialKt "$1" "$work/mnt/server" "$work/secrets"
    umount "$work/mnt"
}

found() {
    python3 -I - "$work/disk.img" "$work/secrets" <<'PY'
import sys
disk = open(sys.argv[1], 'rb').read()
total, hits = {}, {}
for line in open(sys.argv[2]):
    kind, value = line.split()
    total[kind] = total.get(kind, 0) + 1
    hits[kind] = hits.get(kind, 0) + (bytes.fromhex(value) in disk)
print(' '.join(f'{k}={hits[k]}/{total[k]}' for k in total))
PY
}

trial use
before=$(found)
echo "파기 전에 볼륨에서 찾은 것: $before"
trial destroy
after=$(found)
echo "파기 뒤에 볼륨에서 찾은 것: $after"

[[ $before == share=3/3* ]] || { echo "검색이 제대로 되지 않는다"; exit 1; }
[[ $after =~ ^share=0/3\ vault=0/300$ ]] || { echo "실패: 파기한 값이 남았다"; exit 1; }
echo "통과"
