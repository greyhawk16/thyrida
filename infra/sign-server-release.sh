#!/bin/bash
# 서버 릴리스에 서명한다. 프로젝트 주인의 컴퓨터에서만 돌린다. 비밀 열쇠는 이 컴퓨터를 떠나지 않는다.
#
#   sign-server-release.sh [--base <커밋>] <이 버전을 올릴 수 있는 가장 낮은 버전> <same|changed> "<한 줄 설명>"
#
# infra/INSTALL에 적힌 버전과 해시에 서명해 infra/RELEASE를 만든다. 서버의 msgctl update는 이 서명이 맞는 것만 받는다.
#
# 지켜야 하는 것 둘:
# 1. 저장소에 지금 들어 있는 이 파일을 돌리지 않는다. 지난번에 서명하면서 읽은 것을 돌린다.
#    서명이 끝나면 그때 읽은 이 파일을 열쇠 옆에 <열쇠 파일>-sign-server-release.sh로 남긴다. 다음에는 그것을 돌린다.
#        bash ~/.ssh/thyrida-release-sign-server-release.sh ...
#    GitHub 계정을 빼앗은 사람이 저장소의 이 파일을 고쳐 두면 확인을 건너뛰거나 열쇠를 훔칠 수 있다.
#    저장소에서 다시 꺼내 쓰지 않는 것은, 어느 커밋에서 꺼낼지도 저장소가 정하게 되기 때문이다.
#    새 파일은 아래에서 보여 주는 diff로 읽고 승인한 뒤 다음 릴리스부터 쓴다. 저장소를 받아 온 뒤 다른 스크립트를 돌리기 전에 서명한다.
# 2. 보여 주는 diff를 읽는다. 읽지 않고 yes를 치면 서명은 아무것도 막지 못한다. 커밋 제목과 작성자 이름은 꾸밀 수 있다.
#
# 첫 서명 릴리스에는 지난 릴리스가 없다. 직접 확인한 커밋 하나를 --base로 넘기고, 이 파일을 한 번 읽는다.
# 남겨 둔 파일을 잃었을 때도 이 파일을 다시 한 번 읽고 돌린다.
set -euo pipefail
export LC_ALL=C
cd "$(git rev-parse --show-toplevel)"
KEY=${KEY:-$HOME/.ssh/thyrida-release}
PURPOSE=thyrida-server-release
PART='(0|[1-9][0-9]{0,4})'
VERSION="^$PART\\.$PART\\.$PART$"
# 전체를 보여 주는 경로. 이미지를 만드는 방법을 정하는 파일들이다. 나머지는 파일별 줄 수만 보여 준다.
BUILD=(infra .github '*.gradle.kts' gradle gradlew gradlew.bat gradle.properties .gitattributes .dockerignore)
# 증명을 확인할 저장소와 이미지. 지금 받아 온 파일에서 읽지 않는다. 이미지를 만든 뒤의 커밋이 이 값을 바꾸면
# 다른 저장소의 증명으로 통과하기 때문이다. 이 스크립트는 지난번에 읽고 남겨 둔 것을 돌리므로 여기 적힌 값은 믿을 수 있다.
REPO=greyhawk16/thyrida
IMAGE=ghcr.io/greyhawk16/mailbox-messenger

# 첫째 버전이 둘째보다 높으면 0.
higher() {
    local a b i
    IFS=. read -r -a a <<<"$1"
    IFS=. read -r -a b <<<"$2"
    for i in 0 1 2; do
        ((a[i] > b[i])) && return 0
        ((a[i] < b[i])) && return 1
    done
    return 1
}
# 그 커밋의 서버 프로그램이 쓰는 저장 형식 번호.
# 그 커밋의 저장 형식 번호. 번호를 두기 전의 커밋은 1이다.
format_at() {
    local n
    n=$(git show "$1:server/src/main/kotlin/mailbox/server/Format.kt" 2>/dev/null | sed -n 's/^internal const val STORAGE_FORMAT = \([0-9]*\)$/\1/p')
    echo "${n:-1}"
}

# 커밋 제목, 작성자, diff에는 남이 쓴 글이 들어 있다. 터미널을 조종하는 글자, 글의 방향을 뒤집는 글자, 보이지 않는 글자를 ?로 바꿔
# 줄을 가리거나 다르게 보이게 하지 못하게 한다. UTF-8이 아닌 바이트도 ?로 바꾼다.
plain() {
    perl -MEncode -pe '$_ = Encode::decode("UTF-8", $_); s/[\x00-\x08\x0b-\x1f\x7f-\x9f\x{061c}\x{200b}-\x{200f}\x{202a}-\x{202e}\x{2060}-\x{2064}\x{2066}-\x{2069}\x{feff}\x{fffd}]/?/g; $_ = Encode::encode("UTF-8", $_)'
}

# 글이 아니어도 되는 빌드 파일은 이것 하나다. 바뀌면 앞뒤 해시를 보여 준다. Gradle이 배포하는 해시와 견줘 본다.
JAR=gradle/wrapper/gradle-wrapper.jar

# 그 커밋의 그 파일에 0 바이트가 있는지. 파일의 속성 표시는 믿지 않고 내용으로 가린다.
# 스크립트에 0 바이트를 넣으면 bash는 그대로 읽지만 diff는 그 줄을 제대로 보여 주지 못한다. 그런 파일이 있으면 서명하지 않는다.
has_nul() { git cat-file -e "$1:$2" 2>/dev/null && git show "$1:$2" | perl -e 'undef $/; $_ = <STDIN>; exit((defined && /\x00/) ? 0 : 1)'; }
sum_at() {
    git cat-file -e "$1:$2" 2>/dev/null || { echo "(no file)"; return; }
    if command -v shasum >/dev/null; then git show "$1:$2" | shasum -a 256 | cut -d' ' -f1; else git show "$1:$2" | sha256sum | cut -d' ' -f1; fi
}

# build_diff <앞 커밋> <뒤 커밋>: 빌드 파일의 바뀐 곳을 모두 보여 준다.
build_diff() {
    local f text=()
    while IFS= read -r -d '' f; do
        if [[ $f == "$JAR" ]]; then
            printf 'Not text: %s\n  sha256 before: %s\n  sha256 after:  %s\n' "$f" "$(sum_at "$1" "$f")" "$(sum_at "$2" "$f")"
        elif has_nul "$2" "$f"; then
            # 화면에 보여 줄 수 없는 것이 든 파일이다. 아래에서 서명을 거절한다.
            printf 'NUL BYTE in %s. It cannot be shown.\n' "$f"
            : >"$hidden"
        else
            text+=(":(literal)$f")
        fi
    done < <(git diff -z --no-renames --name-only "$1" "$2" -- "${BUILD[@]}")
    [[ ${#text[@]} == 0 ]] || git --no-pager diff --no-color --text --no-ext-diff --no-textconv --no-renames "$1" "$2" -- "${text[@]}"
}

base=
if [[ ${1:-} == --base ]]; then
    base=${2:-}
    shift 2
fi
[[ $# == 3 ]] || { sed -n '2,15p' "$0"; exit 2; }
from=$1 storage=$2 note=$3
install=$(tr -d '\n' <infra/INSTALL)
[[ $install =~ ^([^@]+)@(sha256:[0-9a-f]{64})$ ]] || { echo "infra/INSTALL must be <version>@sha256:<digest>."; exit 1; }
version=${BASH_REMATCH[1]} digest=${BASH_REMATCH[2]}
[[ $version =~ $VERSION ]] || { echo "The version in infra/INSTALL must be three numbers, like 0.1.12."; exit 1; }
[[ $from =~ $VERSION ]] || { echo "The lowest version must be three numbers, like 0.1.11."; exit 1; }
[[ $storage == same || $storage == changed ]] || { echo "The second argument must be same or changed."; exit 1; }
higher "$version" "$from" || { echo "The lowest version ($from) must be lower than the version being signed ($version)."; exit 1; }
[[ ${#note} -ge 1 && ${#note} -le 200 ]] || { echo "The note must be 1 to 200 characters."; exit 1; }
case $note in *[!\ -~]*) echo "The note must be plain ASCII on one line."; exit 1 ;; esac
[[ -f $KEY ]] || { echo "No signing key at $KEY."; exit 1; }
[[ -z $(git status --porcelain) ]] || { echo "There are changes that are not committed. Commit or remove them first."; exit 1; }

# 이미지를 만든 커밋: main에서 infra/VERSION이 이 버전으로 바뀐 커밋. 틀리면 아래의 빌드 증명 확인이 거절한다.
commit=$(git log --first-parent -n 1 --format=%H HEAD -- infra/VERSION)
[[ $(git show "$commit:infra/VERSION") == "$version" ]] || { echo "infra/VERSION was not $version at $commit."; exit 1; }

# 지난 서명 릴리스의 커밋. 거기서부터 바뀐 것을 본다.
if git cat-file -e HEAD:infra/RELEASE 2>/dev/null; then
    [[ -z $base ]] || { echo "--base is only for the first signed release. Later ones start from the last signed release."; exit 1; }
    base=$(git show HEAD:infra/RELEASE | sed -n 's/^commit: \([0-9a-f]\{40\}\)$/\1/p')
    [[ -n $base ]] || { echo "Could not read the commit from the last infra/RELEASE."; exit 1; }
    last=$(git show HEAD:infra/RELEASE | sed -n 's/^version: //p')
    [[ $last =~ $VERSION ]] && higher "$version" "$last" || { echo "The last signed release is $last. $version is not higher, so servers would refuse it."; exit 1; }
else
    [[ -n $base ]] || { echo "This is the first signed release. Pass a commit you checked yourself with --base."; exit 1; }
    base=$(git rev-parse --verify "$base^{commit}")
    [[ $base =~ ^[0-9a-f]{40}$ ]] || { echo "--base is not a commit."; exit 1; }
fi

# 1. 빌드 증명. 이 해시의 이미지가 이 저장소의 main에서, 그 커밋에서, server-image.yml로 만들어졌다고 GitHub가 서명했는지 본다.
#    이것이 없으면 아래에서 읽는 코드와 서명하는 해시가 묶이지 않는다. main은 그대로 두고 이미지만 바꿔 올릴 수 있기 때문이다.
#    이미지를 직접 만들어 올리는 방식으로 바꾸려면 이 함수만 바꾼다.
built_from() {
    command -v gh >/dev/null || { echo "The GitHub CLI (gh) is needed to check where the image was built."; return 1; }
    gh attestation verify "oci://$IMAGE@$digest" --repo "$REPO" --signer-workflow "$REPO/.github/workflows/server-image.yml" \
        --source-ref refs/heads/main --source-digest "$commit" --deny-self-hosted-runners >/dev/null
}
built_from || { echo "GitHub does not say that $digest was built from $commit on main by server-image.yml. Not signed."; exit 1; }
echo "Checked: the image was built on GitHub from $commit on main by server-image.yml."

# 2. 기록이 이어지는지. 이 컴퓨터의 복사본으로 본다. 지난 릴리스의 기록을 덮어쓴 경우를 잡는다.
git merge-base --is-ancestor "$base" "$commit" || { echo "$commit does not come after $base, the last signed release. The history was rewritten. Not signed."; exit 1; }

# 저장 형식 번호가 바뀌었는데 same이라고 서명하면, 새 버전이 켜지지 않을 때 서버가 예전 프로그램으로 되돌아간다.
if [[ $(format_at "$base") != "$(format_at "$commit")" && $storage == same ]]; then
    echo "The storage format number changed from '$(format_at "$base")' to '$(format_at "$commit")'. Sign this release as changed, not same."
    exit 1
fi

# 3. 바뀐 것을 보여 준다.
echo
hidden=$(mktemp -u)
exclude=()
for path in "${BUILD[@]}"; do exclude+=(":(exclude)$path"); done
{
    echo "Commits from $base to $commit:"
    git --no-pager log --no-color --format='  %h %an: %s' "$base..$commit"
    echo
    echo "Lines changed in every other file (added, removed):"
    git --no-pager diff --no-color --text --no-ext-diff --no-textconv --numstat "$base" "$commit" -- . "${exclude[@]}"
    echo
    echo "Full changes to the files that decide how the image is built:"
    build_diff "$base" "$commit"
    echo
    # 이미지를 만든 뒤의 커밋은 이미지에 들어 있지 않다. 그래도 서명할 값(INSTALL)과 다음에 쓸 이 스크립트가 여기서 바뀐다.
    echo "Commits AFTER the image was built (not in the image):"
    git --no-pager log --no-color --format='  %h %an: %s' "$commit..HEAD"
    echo
    echo "Lines changed in every other file after the image was built:"
    git --no-pager diff --no-color --text --no-ext-diff --no-textconv --numstat "$commit" HEAD -- . "${exclude[@]}"
    echo
    echo "Full changes to the build files after the image was built:"
    build_diff "$commit" HEAD
    echo
} | plain
if [[ -e $hidden ]]; then
    rm -f "$hidden"
    echo "A build file other than $JAR has a NUL byte in it, so its changes cannot be shown. Not signed."
    exit 1
fi
echo "version: $version"
echo "image:   $digest"
echo "commit:  $commit"
echo "from:    $from"
echo "storage: $storage"
echo "note:    $note"
read -rp "Type yes to sign this release: " answer
[[ $answer == yes ]] || { echo "Cancelled."; exit 1; }

# 4. 서명한다. 서명은 본문만 덮는다. 예전 서명 블록이 섞이지 않게 본문을 새로 쓴다.
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
printf 'version: %s\nimage: %s\ncommit: %s\ndate: %s\nfrom: %s\nstorage: %s\nnote: %s\n' \
    "$version" "$digest" "$commit" "$(date -u +%Y-%m-%d)" "$from" "$storage" "$note" >"$dir/body"
ssh-keygen -Y sign -f "$KEY" -n "$PURPOSE" "$dir/body"
cat "$dir/body" "$dir/body.sig" >infra/RELEASE
echo "Signed. Commit infra/RELEASE and push it. The checks on GitHub compare it with the key in infra/msgctl."

# 5. 방금 diff로 읽은 이 스크립트를 열쇠 옆에 남긴다. 다음 릴리스는 저장소의 것이 아니라 이것으로 서명한다.
keep=$KEY-sign-server-release.sh
git show HEAD:infra/sign-server-release.sh >"$keep.new"
mv -f "$keep.new" "$keep"
echo "Kept the script you just read as $keep. Run that file for the next release, not the one in the repository."
