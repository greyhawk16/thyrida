#!/bin/bash
# infra/RELEASE를 실수로 잘못 올리는 것을 막는다. GitHub 검사와 sign-server-release가 쓴다.
# 서명이 msgctl에 든 열쇠로 확인되는지, infra/INSTALL과 같은 버전과 해시인지, 저장 형식을 바꾸는 릴리스의 from이 충분히 높은지 본다.
# 공격을 막지는 못한다. 같은 PR에서 열쇠와 서명을 함께 바꾸면 통과한다.
set -euo pipefail
cd "$(dirname "$0")"
[[ -f RELEASE ]] || { echo "There is no infra/RELEASE yet."; exit 0; }
key=$(sed -n 's/^RELEASE_KEY=\${RELEASE_KEY:-\(ssh-ed25519 [A-Za-z0-9+\/=]*\)}$/\1/p' msgctl)
[[ -n $key && $(grep -c '^RELEASE_KEY=' msgctl) == 1 ]] || { echo "Could not read the release key from infra/msgctl."; exit 1; }
[[ $(grep -c '^-----BEGIN SSH SIGNATURE-----$' RELEASE) == 1 && $(tail -n 1 RELEASE) == '-----END SSH SIGNATURE-----' ]] ||
    { echo "infra/RELEASE must end with exactly one signature."; exit 1; }
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
awk -v body="$dir/body" -v sig="$dir/sig" '/^-----BEGIN SSH SIGNATURE-----$/ { s = 1 } { print > (s ? sig : body) }' RELEASE
printf 'release namespaces="thyrida-server-release" %s\n' "$key" >"$dir/allowed"
ssh-keygen -Y verify -f "$dir/allowed" -I release -n thyrida-server-release -s "$dir/sig" <"$dir/body" >/dev/null ||
    { echo "The signature of infra/RELEASE does not match the key in infra/msgctl."; exit 1; }
field() { sed -n "s/^$1: //p" "$dir/body"; }
signed="$(field version)@$(field image)"
[[ $signed == "$(tr -d '\n' <INSTALL)" ]] || { echo "infra/RELEASE is for $signed, but infra/INSTALL says $(tr -d '\n' <INSTALL)."; exit 1; }
# from은 이 버전보다 낮아야 한다. 같거나 높으면 어떤 서버도 이 버전으로 올 수 없다.
IFS=. read -r -a v <<<"$(field version)"
IFS=. read -r -a f <<<"$(field from)"
lower=no
for i in 0 1 2; do
    if ((f[i] < v[i])); then lower=yes; break; fi
    ((f[i] == v[i])) || break
done
[[ $lower == yes ]] || { echo "from: $(field from) must be lower than version: $(field version)."; exit 1; }
# 저장 형식 번호를 모르는 서버 프로그램은 새 형식의 데이터도 그냥 연다. 그런 버전에서 바로 올라오게 두지 않는다.
if [[ $(field storage) == changed ]]; then
    IFS=. read -r -a from <<<"$(field from)"
    IFS=. read -r -a least <<<"$(tr -d '\n' <STORAGE-CHECK)"
    for i in 0 1 2; do
        ((from[i] > least[i])) && break
        ((from[i] == least[i])) || { echo "A release that changes storage must have from: $(tr -d '\n' <STORAGE-CHECK) or later, not $(field from)."; exit 1; }
    done
fi
echo "infra/RELEASE is signed and matches infra/INSTALL ($signed)."
