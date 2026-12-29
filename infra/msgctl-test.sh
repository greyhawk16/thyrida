#!/bin/bash
# msgctl update와 status를 시험한다. root로 돌린다: sudo infra/msgctl-test.sh
#
# msgctl에는 시험을 위한 뒷문이 없다. 그래서 따로 만든 마운트 공간에서 /etc를 시험용 복사본으로 가리고,
# docker, curl, sleep을 가짜로 바꿔 진짜 msgctl을 그대로 돌린다. 서명과 확인은 진짜 ssh-keygen이 한다.
set -euo pipefail
[[ $EUID == 0 ]] || { echo "Run as root."; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d)
trap 'rm -rf "${T:?}"' EXIT
BIN=$T/bin
mkdir -p "$BIN" "$T/keys"
cp -a /etc "$T/etc"
ssh-keygen -q -t ed25519 -N '' -C test -f "$T/keys/good"
ssh-keygen -q -t ed25519 -N '' -C other -f "$T/keys/other"
key() { cut -d' ' -f1,2 "$T/keys/$1.pub"; }
IMAGE=ghcr.io/test/image
D1=sha256:$(printf '1%.0s' {1..64})
D2=sha256:$(printf '2%.0s' {1..64})
D3=sha256:$(printf '3%.0s' {1..64})

cat >"$BIN/docker" <<'DOCKER'
#!/bin/bash
# 가짜 docker. 상태는 $FAKE 아래 파일에 둔다.
name() { echo "${1//[\/:@]/_}"; }
echo "docker $*" >>"$FAKE/calls"
case $1 in
    inspect)
        if [[ $2 != -f ]]; then [[ -f $FAKE/container ]]; exit; fi
        target=$4
        if [[ $target == mailbox ]]; then
            [[ -f $FAKE/container ]] || exit 1
            target=$(cat "$FAKE/container")
        else
            [[ -f $FAKE/pulled/$(name "$target") ]] || exit 1
        fi
        case $3 in
            *Labels*) cat "$FAKE/registry/$(name "$target")" ;;
            *Image*) echo "$target" ;;
            *Running*) if [[ -f $FAKE/sick/$(name "$target") || -f $FAKE/stopped ]]; then echo "false 0"; else echo "true 0"; fi ;;
        esac
        ;;
    pull)
        [[ -f $FAKE/registry/$(name "$2") ]] || { echo "manifest unknown" >&2; exit 1; }
        touch "$FAKE/pulled/$(name "$2")"
        ;;
    rm) : >"$FAKE/removed"; mv -f "$FAKE/container" "$FAKE/removed" 2>/dev/null; mv -f "$FAKE/stopped" "$FAKE/removed" 2>/dev/null; true ;;
    run) echo "${!#}" >"$FAKE/container"; echo "started ${!#}" >>"$FAKE/events" ;;
    stop) touch "$FAKE/stopped"; echo "stopped" >>"$FAKE/events" ;;
    cp) [[ -f $FAKE/newmsgctl ]] && cp "$FAKE/newmsgctl" "$4" ;;
    logs | image) ;;
    *) exit 1 ;;
esac
DOCKER
cat >"$BIN/curl" <<'CURL'
#!/bin/bash
# 가짜 curl. 릴리스 파일은 $FAKE/release를 주고, 서버 접속은 켜진 이미지가 멀쩡한지로 답한다.
name() { echo "${1//[\/:@]/_}"; }
url=${!#}
out=
while [[ $# -gt 0 ]]; do
    [[ $1 == -o ]] && out=$2
    shift
done
if [[ $url == https://raw.githubusercontent.com/* ]]; then
    echo "$url" >>"$FAKE/fetched"
    [[ -f $FAKE/curl-fails ]] && exit "$(cat "$FAKE/curl-fails")"
    if [[ $(wc -c <"$FAKE/release") -gt 4096 && ! -f $FAKE/curl-ignores-size ]]; then
        head -c 4096 "$FAKE/release" >"$out"
        exit 63
    fi
    cp "$FAKE/release" "$out"
    exit 0
fi
[[ -f $FAKE/container && ! -f $FAKE/stopped && ! -f $FAKE/sick/$(name "$(cat "$FAKE/container")") ]] || exit 7
CURL
printf '#!/bin/bash\n' >"$BIN/sleep"
chmod 755 "$BIN/"*

flat() { echo "${1//[\/:@]/_}"; }
# image <이름표> <해시> <라벨>
image() { echo "$3" >"$FAKE/registry/$(flat "$IMAGE:$1@$2")"; }
sick() { touch "$FAKE/sick/$(flat "$IMAGE:$1@$2")"; }

# 시험마다 새 폴더에서 처음 상태로: 0.1.11이 돌고 있고, 저장소에는 0.1.12와 0.1.13 이미지가 있다.
round=0
reset() {
    round=$((round + 1))
    FAKE=$T/state$round
    ETC=$T/etc$round
    mkdir -p "$FAKE/registry" "$FAKE/pulled" "$FAKE/sick"
    cp -a "$T/etc" "$ETC"
    image 0.1.11 "$D1" 0.1.11
    image 0.1.12 "$D2" 0.1.12
    image 0.1.13 "$D3" 0.1.13
    touch "$FAKE/pulled/$(flat "$IMAGE:0.1.11@$D1")"
    echo "$IMAGE:0.1.11@$D1" >"$FAKE/container"
    : >"$FAKE/calls"
    : >"$FAKE/events"
    conf
    cp "$here/msgctl" "$FAKE/msgctl"
}
# conf [더할 줄...] : 서버의 설정 파일. 열쇠는 시험용 열쇠다.
conf() { printf '%s\n' "IMAGE=$IMAGE" "ADDRESS=192.0.2.1" "RELEASE_KEY=\"${KEYS:-$(key good)}\"" "$@" >"$ETC/mailbox.conf"; }

# release <열쇠> <용도> 줄... : 서명한 릴리스 파일을 만든다.
release() {
    local k=$1 purpose=$2
    shift 2
    printf '%s\n' "$@" >"$FAKE/body"
    ssh-keygen -q -Y sign -f "$T/keys/$k" -n "$purpose" <"$FAKE/body" >"$FAKE/body.sig" 2>/dev/null
    cat "$FAKE/body" "$FAKE/body.sig" >"$FAKE/release"
}
lines() {
    printf '%s\n' "version: ${1:-0.1.12}" "image: ${2:-$D2}" "commit: $(printf 'c%.0s' {1..40})" "date: 2026-12-29" "from: ${3:-0.1.11}" \
        "storage: ${4:-same}" "note: ${5:-Signed updates.}"
}
good() { mapfile -t L < <(lines "$@"); release good thyrida-server-release "${L[@]}"; }

inside() { PATH=$BIN:$PATH FAKE=$FAKE unshare -m bash -c 'mount --bind "$1" /etc && shift && exec "$@"' _ "$ETC" "$@"; }
# 터미널 없이 돌린다. 결과는 OUT과 CODE에.
run() {
    CODE=0
    OUT=$(inside "$FAKE/msgctl" "$@" 2>&1 </dev/null) || CODE=$?
}
# 터미널에서 돌리고 [answers]를 친다.
typed() {
    local answers=$1
    shift
    CODE=0
    OUT=$(printf '%b' "$answers" | inside script -qec "$FAKE/msgctl $*" /dev/null 2>&1) || CODE=$?
}

failed=0
count=0
check() { # check <설명> <조건...>
    local what=$1
    shift
    count=$((count + 1))
    if "$@"; then return; fi
    failed=$((failed + 1))
    echo "FAIL: $what"
    echo "  exit $CODE, output: $OUT"
    echo "  events: $(tr '\n' ';' <"$FAKE/events")"
}
says() { [[ $OUT == *"$1"* ]]; }
silent() { [[ $OUT != *"$1"* ]]; }
untouched() { [[ ! -s $FAKE/events && $(cat "$FAKE/container") == "$IMAGE:0.1.11@$D1" ]] && ! grep -q '^docker pull' "$FAKE/calls"; }
runs() { [[ $(cat "$FAKE/container") == "$1" && ! -f $FAKE/stopped ]]; }
refused() { [[ $CODE != 0 ]] && untouched && says "$1"; }
seen() { [[ $(cat "$ETC/mailbox.seen" 2>/dev/null) == "$1" ]]; }

# --- 제대로 된 릴리스 ---
reset; good
typed 'yes\n' update
check "서명된 새 버전을 yes로 올린다" runs "$IMAGE:0.1.12@$D2"
check "올린 뒤 버전을 말한다" says "Updated to version 0.1.12"
check "버전과 날짜를 보여 준다" says "Signed release: 0.1.12 (2026-12-29)"
check "설명을 보여 준다" says "Note: Signed updates."
check "받는 주소는 기본 저장소의 raw 파일" grep -qx 'https://raw.githubusercontent.com/greyhawk16/thyrida/main/infra/RELEASE' "$FAKE/fetched"
check "본 가장 높은 버전을 적는다" seen 0.1.12

reset; good
typed 'no\n' update
check "yes가 아니면 건드리지 않는다" refused "Cancelled."

reset; good
run update
check "터미널이 아니면 건드리지 않는다" refused "in a terminal"

reset; good
run status
check "status가 새 버전을 알린다" says "Latest: 0.1.12 (2026-12-29). Run: msgctl update"
check "status는 건드리지 않는다" untouched

reset; good 0.1.11 "$D1"
run status
check "status가 최신이라고 한다" says "This server is up to date."

reset; good; image 0.1.11 "$D1" dev
run status
check "돌고 있는 버전을 모르면 최신이라고 하지 않는다" eval 'says "version is not known" && ! says "up to date" && ! says "Run: msgctl update"'

reset; good; echo 28 >"$FAKE/curl-fails"
run status
check "status가 받지 못하면 그렇게만 쓴다" says "Latest: could not check."
check "status가 받지 못해도 끝까지 돈다" says "Members:"

# --- 서명 ---
reset; good; sed -i 's/^note: Signed/note: signed/' "$FAKE/release"
typed 'yes\n' update
check "한 바이트를 바꾼 릴리스" refused "signature of the release file is wrong"
check "서명이 틀리면 기록도 쓰지 않는다" [ ! -e "$ETC/mailbox.seen" ]

reset; mapfile -t L < <(lines); release other thyrida-server-release "${L[@]}"
typed 'yes\n' update
check "다른 열쇠의 서명" refused "signature of the release file is wrong"

reset; mapfile -t L < <(lines); release good file "${L[@]}"
typed 'yes\n' update
check "다른 용도 이름의 서명" refused "signature of the release file is wrong"

reset; good; echo "version: 0.1.13" >>"$FAKE/release"
typed 'yes\n' update
check "END 뒤에 줄을 붙인 파일" refused "exactly one signature"

reset; good; cat "$FAKE/body.sig" >>"$FAKE/release"
typed 'yes\n' update
check "BEGIN 줄이 둘인 파일" refused "exactly one signature"

reset; good; lines >"$FAKE/release"
typed 'yes\n' update
check "서명이 없는 파일" refused "exactly one signature"

reset; good; KEYS="$(key other)"$'\n'"$(key good)" conf
typed 'yes\n' update
check "줄이 둘인 열쇠 설정" refused "no release key"

reset; good; conf 'REPO=a/b/../c'
typed 'yes\n' update
check "owner/name 모양이 아닌 저장소 설정" refused "owner/name"

reset; good; conf 'REPO=someone/fork'
run status
check "저장소 설정을 따른다" grep -qx 'https://raw.githubusercontent.com/someone/fork/main/infra/RELEASE' "$FAKE/fetched"

# --- 버전 ---
reset; good 0.1.11 "$D1"
typed 'yes\n' update
check "같은 버전이면 건드리지 않는다" untouched
check "같은 버전이면 최신이라고 한다" says "already runs the latest version"

reset; good 0.1.10 "$D1" 0.1.9
typed 'yes\n' update
check "낮은 버전" refused "older than this server"

for bad in 0.1.12-rc1 00.1.12 0.1 1.2.3.4 v0.1.12 0.1.012; do
    reset; good "$bad"
    typed 'yes\n' update
    check "버전이 아닌 $bad" refused "does not have the expected lines"
done

reset; good 0.1.13 "$D3" 0.1.12
typed 'yes\n' update
check "from보다 낮은 서버" refused "can only be installed over 0.1.12 or later"

reset; good 0.2.0 "$D3"; image 0.2.0 "$D3" 0.2.0
typed 'yes\n' update
check "0.2.0은 0.1.11보다 높다" runs "$IMAGE:0.2.0@$D3"

reset; good 0.1.100 "$D3"; image 0.1.100 "$D3" 0.1.100
typed 'yes\n' update
check "0.1.100은 0.1.11보다 높다" runs "$IMAGE:0.1.100@$D3"

# --- 숨긴 새 버전 ---
reset; good 0.1.13 "$D3"
run status
good 0.1.12
run status
check "전에 본 것보다 낮은 릴리스는 status가 받지 않는다" eval 'says "Latest: could not check. This server has seen signed release 0.1.13 before" && ! says "Run: msgctl update"'
check "낮은 것을 받아도 기록은 내려가지 않는다" seen 0.1.13
typed 'yes\n' update
check "전에 본 것보다 낮은 릴리스로는 업데이트하지 않는다" eval '[[ $CODE != 0 ]] && says "which is lower" && untouched'
rm "$ETC/mailbox.seen"
typed 'yes\n' update
check "기록을 지우면 다시 받는다" runs "$IMAGE:0.1.12@$D2"

# --- 줄의 모양 ---
reset; mapfile -t L < <(lines); release good thyrida-server-release "${L[@]}" "extra: 1"
typed 'yes\n' update
check "모르는 줄" refused "does not have the expected lines"

reset; mapfile -t L < <(lines); release good thyrida-server-release "${L[@]:0:6}"
typed 'yes\n' update
check "빠진 줄" refused "does not have the expected lines"

reset; mapfile -t L < <(lines); release good thyrida-server-release "${L[1]}" "${L[0]}" "${L[@]:2}"
typed 'yes\n' update
check "순서가 바뀐 줄" refused "does not have the expected lines"

reset; good 0.1.12 "$D2" 0.1.11 same $'Fine.\e[2J\e[1;1HThis server already runs the latest version'
typed 'yes\n' update
check "설명 속 제어 문자" refused "does not have the expected lines"

reset; good 0.1.12 "$D2" 0.1.11 same '한글 설명'
typed 'yes\n' update
check "설명 속 ASCII가 아닌 글자" refused "does not have the expected lines"

reset; good 0.1.12 "$D2" 0.1.11 maybe
typed 'yes\n' update
check "모르는 storage 값" refused "does not have the expected lines"

reset; good 0.1.12 "sha256:abc"
typed 'yes\n' update
check "해시가 아닌 image 값" refused "does not have the expected lines"

# --- 받기 ---
reset; mapfile -t L < <(lines); for _ in $(seq 60); do L+=("pad: $(printf 'x%.0s' {1..80})"); done
release good thyrida-server-release "${L[@]}"
typed 'yes\n' update
check "4 KB를 넘는 파일 (curl이 끊음)" refused "Could not download"
touch "$FAKE/curl-ignores-size"
typed 'yes\n' update
check "4 KB를 넘는 파일 (curl이 끊지 않아도)" refused "Could not download"

for code in 6 22 28 47 60; do
    reset; good; echo "$code" >"$FAKE/curl-fails"
    typed 'yes\n' update
    check "받기 실패 (curl $code)" refused "Could not download"
done

# --- 이미지 ---
reset; good 0.1.12 "$D3"
typed 'yes\n' update
check "서명된 해시의 이미지가 저장소에 없으면 켜지 않는다" [ ! -s "$FAKE/events" ]
check "없는 이미지 뒤에도 예전 것이 돈다" runs "$IMAGE:0.1.11@$D1"

reset; good; image 0.1.12 "$D2" 0.1.99
typed 'yes\n' update
check "라벨이 다른 이미지는 켜지 않는다" [ ! -s "$FAKE/events" ]
check "라벨이 다르다고 말한다" says "not 0.1.12. It was not started"
check "라벨이 다른 이미지 뒤에도 예전 것이 돈다" runs "$IMAGE:0.1.11@$D1"

reset; good; sick 0.1.12 "$D2"
typed 'yes\n' update
check "켜지지 않으면 되돌린다 (storage: same)" runs "$IMAGE:0.1.11@$D1"
check "되돌렸다고 말한다" says "Going back to the previous version"
check "되돌리면 실패로 끝난다" [ "$CODE" != 0 ]

reset; good 0.1.12 "$D2" 0.1.11 changed; sick 0.1.12 "$D2"
typed 'yes\n' update
check "storage: changed면 경고한다" says "cannot go back to 0.1.11"
check "storage: changed에서 켜지지 않으면 예전 이미지를 켜지 않는다" [ "$(grep -c '^started' "$FAKE/events")" = 1 ]
check "storage: changed에서 켜지지 않으면 멈춘 채 둔다" [ -f "$FAKE/stopped" ]
check "되돌리지 않았다고 말한다" says "previous version was NOT started again"
check "storage: changed 실패는 실패로 끝난다" [ "$CODE" != 0 ]

reset; good 0.1.12 "$D2" 0.1.11 changed
typed 'yes\n' update
check "storage: changed도 켜지면 올라간다" runs "$IMAGE:0.1.12@$D2"

# --- 수동 경로 ---
for bad in 0.1.12 latest "0.1.12@sha256:abc" "@$D2" "0.1.12@md5:${D2#sha256:}"; do
    reset
    typed 'yes\n' update "$bad"
    check "해시 없는 수동 명령 $bad" refused "Usage: msgctl update"
done

reset
run update "0.1.12@$D2"
check "해시를 준 수동 경로는 터미널과 yes 없이 된다 (첫 부팅)" runs "$IMAGE:0.1.12@$D2"
check "수동 경로는 서명을 확인하지 않는다고 말한다" says "does not check a signature"
check "수동 경로는 릴리스 파일을 받지 않는다" [ ! -e "$FAKE/fetched" ]

reset; mv "$FAKE/container" "$FAKE/removed"
[[ $(tr -d '\n' <"$here/INSTALL") =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)@sha256:[0-9a-f]{64}$ ]] || { echo "infra/INSTALL has an unexpected shape."; exit 1; }
first=$(tr -d '\n' <"$here/INSTALL")
image "${first%@*}" "${first#*@}" "${first%@*}"
run update "$first"
check "첫 부팅: INSTALL의 값 그대로 설치된다" runs "$IMAGE:$first"

reset; image 0.1.10 "$D3" 0.1.10
run update "0.1.10@$D3"
check "수동 경로로 이전 버전으로 내릴 수 있다" runs "$IMAGE:0.1.10@$D3"

reset; sick 0.1.12 "$D2"
run update "0.1.12@$D2"
check "수동 경로도 켜지지 않으면 되돌린다" runs "$IMAGE:0.1.11@$D1"

reset; image 0.1.12 "$D2" 0.1.13
run update "0.1.12@$D2"
check "수동 경로도 라벨이 다르면 켜지 않는다" [ ! -s "$FAKE/events" ]

# --- 새 msgctl ---
reset; good; sed "s|^RELEASE_KEY=.*|RELEASE_KEY=\${RELEASE_KEY:-$(key other)}|" "$here/msgctl" >"$FAKE/newmsgctl"
typed 'yes\nno\n' update
check "새 msgctl의 열쇠 줄이 바뀌면 크게 경고한다" says "THE RELEASE KEY IS DIFFERENT"
check "바꾸지 않겠다고 하면 msgctl은 그대로다" cmp -s "$here/msgctl" "$FAKE/msgctl"

reset; good; { cat "$here/msgctl"; echo "# 새 줄"; } >"$FAKE/newmsgctl"
typed 'yes\nno\n' update
check "열쇠 줄이 같으면 그 경고는 없다" silent "THE RELEASE KEY IS DIFFERENT"

if ((failed)); then
    echo "$failed of $count checks failed."
    exit 1
fi
echo "All $count checks passed."
