#!/bin/bash
# commit-msg가 막을 커밋을 막고, 나머지는 통과시키는지 임시 저장소에서 본다.
set -euo pipefail
hooks=$(cd "$(dirname "$0")" && pwd)
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
unset GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL
# 이 파일도 훅의 검사를 받으므로 주소를 이어 붙여 만든다.
at=@
gmail="Some.One+x${at}Gmail.com"
naver="someone${at}naver.com"
git init -q "$dir"
cd "$dir"
git config user.name Test
git config user.email "1+test${at}users.noreply.github.com"
git config core.hooksPath "$hooks"
fail() { echo "FAILED: $1"; exit 1; }
allowed() { local name=$1; shift; "$@" >out 2>&1 || { cat out; fail "$name was blocked"; }; }
# 다른 까닭으로 실패한 것을 막은 것으로 세지 않도록 문구까지 본다.
blocked() {
    local name=$1 where=$2; shift 2
    if "$@" >out 2>&1; then fail "$name was allowed"; fi
    grep -q "personal email in $where: " out || { cat out; fail "$name failed for another reason"; }
}
commit() { git commit -q --allow-empty "$@"; }
range() { "$hooks/commit-msg" --range "$1" "$2"; }
# 훅을 건너뛴 커밋도 PR 검사가 찾는지, 그리고 그 기록에 주소를 남기지 않는지 본다.
caught() {
    if range HEAD~1 HEAD >out 2>&1; then fail "the range check missed: $1"; fi
    grep -q "^Personal email in $(git rev-parse HEAD): $1\$" out || { cat out; fail "the range check failed for another reason: $1"; }
    if grep -q "$at" out; then fail "the range check printed an address"; fi
}
echo out >.git/info/exclude

echo "user${at}example.com gmail naver.com" >plain
git add plain
allowed "a clean commit" commit -m "첫 커밋" -m "Co-Authored-By: Claude <noreply${at}anthropic.com>"
start=$(git rev-parse HEAD)

blocked "author" author commit -m x --author="Test <$gmail>"
blocked "committer" committer env GIT_COMMITTER_EMAIL="$naver" git commit -q --allow-empty -m x
blocked "message" "commit message" commit -m "ask $gmail"
printf 'text\n주소 %s\n' "$naver" >file
git add file
blocked "file" "staged files" commit -m x
printf 'bin\0\377%s\0' "$gmail" >file
git add file
blocked "binary file" "staged files" commit -m x

commit --no-verify -m "a file with an address"
caught files
git rm -q file
allowed "removing an address" commit -m "remove it"
allowed "the range check of a removal" range HEAD~1 HEAD
if range "$start" HEAD >out 2>&1; then fail "the range check missed an address that a later commit removed"; fi

commit --no-verify -m x --author="Test <$gmail>"
caught author
GIT_COMMITTER_EMAIL=$naver git commit -q --no-verify --allow-empty -m x
caught committer
commit --no-verify -m "ask $naver"
caught "commit message"

# 병합하면서만 넣은 주소
clean=$(git rev-parse HEAD)
git switch -q -c side
echo side >side
git add side
commit -m side
git switch -q -
commit -m main
git merge -q --no-commit side
echo "$gmail" >merged
git add merged
git commit -q --no-verify -m merge
caught files

if range "$clean" "$clean" >out 2>&1; then fail "an empty range passed"; fi
if range 0000000000000000000000000000000000000001 HEAD >out 2>&1; then fail "an unknown base passed"; fi
echo "commit-msg blocks personal email addresses."
