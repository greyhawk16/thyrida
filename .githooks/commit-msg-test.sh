#!/bin/bash
# commit-msg와 pre-push가 막을 것을 막고, 나머지는 통과시키는지 임시 저장소에서 본다.
set -euo pipefail
hooks=$(cd "$(dirname "$0")" && pwd)
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
# git이 부른 자리에서 돌면 GIT_DIR이 진짜 저장소를 가리킨다.
unset $(git rev-parse --local-env-vars)
unset GIT_AUTHOR_NAME GIT_AUTHOR_EMAIL GIT_COMMITTER_NAME GIT_COMMITTER_EMAIL
# 이 파일도 훅의 검사를 받으므로 주소를 이어 붙여 만든다.
at=@
gmail="Some.One+x${at}Gmail.com"
naver="someone${at}naver.com"
git init -q --bare "$dir/remote"
git init -q "$dir/work"
cd "$dir/work"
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
range() { "$hooks/commit-msg" --commits "$1..$2"; }
# 훅을 건너뛴 커밋도 PR 검사가 찾는지, 그리고 그 기록에 주소를 남기지 않는지 본다.
caught() {
    if range HEAD~1 HEAD >out 2>&1; then fail "the range check missed: $1"; fi
    grep -q "^Personal email in $(git rev-parse HEAD): $1\$" out || { cat out; fail "the range check failed for another reason: $1"; }
    if grep -q "$at" out; then fail "the range check printed an address"; fi
}
echo out >.git/info/exclude
git remote add origin ../remote

echo "user${at}example.com gmail naver.com" >plain
git add plain
allowed "a clean commit" commit -m "첫 커밋" -m "Co-Authored-By: Claude <noreply${at}anthropic.com>"
start=$(git rev-parse HEAD)
allowed "a clean push" git push -q origin HEAD:main

blocked "author" author commit -m x --author="Test <$gmail>"
blocked "committer" committer env GIT_COMMITTER_EMAIL="$naver" git commit -q --allow-empty -m x
blocked "message" "commit message" commit -m "ask $gmail"
blocked "message line with #" "commit message" commit -m x -m "# $gmail"
printf 'text\n주소 %s\n' "$naver" >file
git add file
blocked "file" "staged files" commit -m x
printf 'bin\0\377%s\0' "$gmail" >file
git add file
blocked "binary file" "staged files" commit -m x

iconv -f UTF-8 -t UTF-16 <<<"$gmail" >file
git add file
blocked "UTF-16 file" "staged files" commit -m x
git rm -qf file
echo text >"$naver"
git add "$naver"
blocked "file name" "file names" commit -m x
git rm -qf "$naver"
echo text >"$naver"
git add "$naver"
commit --no-verify -m "a file name with an address"
git rm -q "$naver"
allowed "removing a file with an address in its name" env GIT_EDITOR='sed -i.bak "1s/^/remove it/"' git commit -q

echo "$gmail" >file
git add file

commit --no-verify -m "a file with an address"
caught files
git rm -q file
allowed "removing an address" env GIT_EDITOR='sed -i.bak "1s/^/remove it/"' git commit -q -v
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
git merge -q --no-commit side >/dev/null 2>&1
echo "$gmail" >merged
git add merged
git commit -q --no-verify -m merge
caught files

# commit-msg를 거치지 않는 길은 pre-push가 막는다.
push_blocked() {
    if git push -q origin "$2" >out 2>&1; then fail "the push of $1 was allowed"; fi
    grep -q "^Push blocked" out || { cat out; fail "the push of $1 failed for another reason"; }
    if grep -q "$at" out; then fail "the push check printed an address"; fi
}
push_blocked "skipped commits" HEAD:refs/heads/skipped
git switch -q -c amended "$start"
echo "$gmail" >file
git add file
commit --no-verify -m bad
git commit -q --amend -m good
push_blocked "an amended commit" HEAD:refs/heads/amended
bad=$(git rev-parse HEAD)
git switch -q -c picked "$start"
commit -m first
git cherry-pick "$bad" >/dev/null
push_blocked "a cherry-picked commit" HEAD:refs/heads/picked
GIT_COMMITTER_EMAIL=$naver git tag -a -m v1 v1 "$start"
push_blocked "a tag" v1
git tag -a -m v2 v2 v1 2>/dev/null
push_blocked "a tag of a tag" v2
push_blocked "a branch name" "$start:refs/heads/$naver"
# 기록을 다시 쓴 뒤에 남은 origin/*
git update-ref refs/remotes/origin/old "$bad"
push_blocked "a commit that only a stale origin/old has" "$bad:refs/heads/old"
git replace "$bad" "$start"
push_blocked "a replaced commit" "$bad:refs/heads/old"
git replace -d "$bad" >/dev/null
git config log.showRoot false
git switch -q --orphan root
echo "$gmail" >file
git add file
commit --no-verify -m root
push_blocked "a root commit" root
# 서명한 태그를 병합한 커밋의 머리말
raw=$(git cat-file commit "$start" | awk -v tag="mergetag object $start\n type commit\n tag s\n tagger T <$gmail> 1 +0000" '{print} /^committer /{print tag}')
push_blocked "a merged signed tag" "$(git hash-object -t commit -w --stdin <<<"$raw"):refs/heads/signed"
git switch -q -c good "$start"
commit -m good
allowed "a push of new clean commits" git push -q origin good
allowed "deleting a branch" git push -q origin :good

# git이 실패하면 통과시키지 않는다.
mkdir "$dir/bin"
printf '#!/bin/sh\ncase " $* " in *" --text "*) exit 129 ;; esac\nexec "%s" "$@"\n' "$(command -v git)" >"$dir/bin/git"
chmod +x "$dir/bin/git"
if PATH="$dir/bin:$PATH" range "$start" HEAD >out 2>&1; then fail "a failing git passed"; fi
grep -q "git .*show .* failed" out || { cat out; fail "the failing git was not reported"; }

if range "$clean" "$clean" >out 2>&1; then fail "an empty range passed"; fi
if range 0000000000000000000000000000000000000001 HEAD >out 2>&1; then fail "an unknown base passed"; fi
echo "The hooks block personal email addresses."
