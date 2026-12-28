#!/bin/bash
# 새 ext4 볼륨에서 서버를 쓴 뒤, 볼륨 전체(빈 공간과 저널 포함)에서 남으면 안 되는 값을 찾는다.
# 1) 비밀번호를 바꾸기 전의 서버 조각, 10번 틀려 파기한 가입자의 서버 조각과 두 보관함(1:1용, 그룹용), 가입자 번호
# 2) 앱에서 지운 대화와 사진, 전달했거나 기한이 지난 사진과 파일, 전달한 봉투와 우편함 번호, 대화 원문, 신원 키, 접속 IP
# 3) 나간 방과 지운 닫힌 방의 그룹용 보관함 칸, 방의 봉투와 우편함 번호, 방의 글, 방과 사람의 이름, 방 번호와 서명 키, 기록
# Linux의 root 권한이 필요하다. 사용법: sudo app/harness/volume-check.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
./gradlew -q :app:harness:classes
cp_=$(./gradlew -q :app:harness:printClasspath | tail -1)

work=$(mktemp -d)
trap 'mountpoint -q "$work/mnt" && umount "$work/mnt"; rm -rf "$work"' EXIT
mkdir "$work/mnt"

new_disk() {
    truncate -s 0 "$work/disk.img"
    truncate -s 144M "$work/disk.img"
    mkfs.ext4 -q "$work/disk.img"
    : > "$work/secrets"
}

trial() {
    mount -o loop "$work/disk.img" "$work/mnt"
    java -cp "$cp_" mailbox.harness.VolumeTrialKt "$1" "$work/mnt/server" "$work/secrets"
    umount "$work/mnt"
}

talk() {
    mount -o loop "$work/disk.img" "$work/mnt"
    java -cp "$cp_" mailbox.harness.TalkTrialKt "$1" "$work/mnt/server" "$work/phones" "$work/secrets"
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

new_disk
trial use
before=$(found)
echo "파기 전에 볼륨에서 찾은 것: $before"
trial destroy
after=$(found)
echo "파기 뒤에 볼륨에서 찾은 것: $after"

[[ $before == replaced=0/3\ share=3/3* && $before =~ group=[1-9][0-9]*/450 ]] || { echo "검색이 제대로 되지 않는다"; exit 1; }
[[ $after =~ ^replaced=0/3\ share=0/3\ member=0/3\ vault=0/300\ group=0/450$ ]] || { echo "실패: 파기한 값이 남았다"; exit 1; }

new_disk
talk talk
before=$(found)
echo "대화한 뒤에 볼륨에서 찾은 것: $before"
talk delete
after=$(found)
echo "대화를 지운 뒤에 볼륨에서 찾은 것: $after"
[[ $before =~ photo=([0-9]+)/([0-9]+) && ${BASH_REMATCH[1]} -gt 0 && ${BASH_REMATCH[1]} == "${BASH_REMATCH[2]}" ]] || { echo "검색이 제대로 되지 않는다"; exit 1; }
[[ $after == *photo=0/* ]] || { echo "실패: 지운 사진이 남았다"; exit 1; }
# 서버에 남으면 안 되는 값이 없는지 본다.
clean() {
    [[ $1 =~ live=([0-9]+)/([0-9]+)\  && ${BASH_REMATCH[1]} == "${BASH_REMATCH[2]}" ]] || { echo "검색이 제대로 되지 않는다"; exit 1; }
    [[ $1 == *" dead=0/"* && $1 != *envelope=[1-9]* && $1 != *mailbox=[1-9]* && $1 == *parcel=0/* && $1 == *"identity=0/6 text=0/2 ip=0/1"* ]] || { echo "실패: 남으면 안 되는 값이 남았다"; exit 1; }
}
clean "$before"
clean "$after"

talk room
before=$(found)
echo "방에서 대화한 뒤에 볼륨에서 찾은 것: $before"
talk leave
after=$(found)
echo "방에서 나가고 닫힌 방을 지운 뒤에 볼륨에서 찾은 것: $after"
[[ $before =~ room-slot=([0-9]+)/([0-9]+) && ${BASH_REMATCH[1]} -gt 0 && ${BASH_REMATCH[1]} == "${BASH_REMATCH[2]}" ]] || { echo "검색이 제대로 되지 않는다"; exit 1; }
[[ $after == *room-slot=0/* ]] || { echo "실패: 지운 방의 보관함 칸이 남았다"; exit 1; }
for result in "$before" "$after"; do
    clean "$result"
    [[ $result =~ room-key=0/[1-9][0-9]*\  && $result =~ room-name=0/5\  && $result == *room-text=0/2* ]] || { echo "실패: 방의 열쇠, 이름, 글이 서버에 남았다"; exit 1; }
done
echo "통과"
