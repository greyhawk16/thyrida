#!/bin/bash
# 공개할 APK를 배포용 서명 열쇠로 서명한다. 열쇠는 이 컴퓨터에만 있고, 비밀번호는 화면에 보이지 않는다.
#   sign-release.sh new-key <옛 열쇠.keystore>     배포용 열쇠를 만들고, 옛 열쇠에서 넘어왔다는 증명을 만든다. 한 번만 한다.
#   sign-release.sh sign <mailbox.apk> <나올.apk>
# macOS의 bash 3.2에서도 돈다.
set -euo pipefail
umask 077
HOME_DIR=${THYRIDA_KEYS:-$HOME/.thyrida-signing}
KEY=$HOME_DIR/thyrida-release.p12
LINEAGE=$HOME_DIR/lineage # 비밀이 아니다. 옛 열쇠가 새 열쇠에 서명한 기록이다.
ALIAS=thyrida

die() { echo "멈췄어요: $*" >&2; exit 1; }

find_apksigner() {
    local sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
    ls "$sdk"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1
}
APKSIGNER=$(find_apksigner)
[[ -n $APKSIGNER ]] || die "apksigner를 찾지 못했어요. ANDROID_HOME을 정해 주세요."
# 비밀번호를 만든 뒤에 멈추지 않게 먼저 본다. 맥에는 Java가 없어도 keytool이라는 이름은 있다.
WHY=$("$APKSIGNER" version 2>&1) && WHY=$(keytool -help 2>&1) || die "Java(JDK)를 쓸 수 없어요.
$WHY"

ask() {
    printf '%s' "$1" >&2
    read -rs PASS
    echo >&2
    PASS=${PASS//[[:space:]]/} # 붙여 넣을 때 딸려 온 줄바꿈과 공백
    export PASS
}

fingerprint() { "$APKSIGNER" verify --print-certs "$1" 2>/dev/null | sed -n 's/^.*certificate SHA-256 digest: //p' | head -1; }

new_key() {
    local old=$1 saved
    [[ -f $old ]] || die "옛 열쇠 파일이 없어요: $old"
    [[ ! -e $KEY ]] || die "이미 만들었어요. 다시 만들면 이미 나눠 준 앱을 업데이트할 수 없어요: $HOME_DIR"
    [[ ! -e $LINEAGE ]] || die "전에 만든 증명은 있는데 열쇠가 없어요. 다른 곳에 옮겨 둔 열쇠를 여기에 되돌려 놓으세요: $KEY
만들다 끊긴 것이 확실할 때만 $LINEAGE 을 직접 지우고 다시 하세요."
    mkdir -p "$HOME_DIR"
    rm -f "$KEY.tmp" "$LINEAGE.tmp" # 만들다 만 것
    trap 'rm -f "$KEY.tmp" "$LINEAGE.tmp"' EXIT
    saved=$(LC_ALL=C openssl rand -hex 20)
    if command -v pbcopy >/dev/null; then
        printf '%s' "$saved" | pbcopy
        echo "비밀번호를 만들어 클립보드에 복사했어요. 화면에는 보여 주지 않아요."
    else
        printf '%s\n' "$saved" >"$HOME_DIR/password"
        echo "비밀번호를 $HOME_DIR/password 에 적었어요. 옮겨 적은 뒤 지우세요."
    fi
    echo "비밀번호 관리자에 'Thyrida 서명 열쇠'로 저장하세요. 잃어버리면 앱을 다시는 업데이트할 수 없어요."
    ask "저장한 비밀번호를 비밀번호 관리자에서 다시 복사해 붙여 넣고 Enter: "
    [[ $PASS == "$saved" ]] || die "비밀번호가 달라요. 아무것도 만들지 않았어요. 처음부터 다시 하세요."
    keytool -genkeypair -keystore "$KEY.tmp" -storetype PKCS12 -alias $ALIAS -keyalg RSA -keysize 4096 -validity 18250 \
        -dname "CN=Thyrida" -storepass:env PASS -keypass:env PASS || die "열쇠를 만들지 못했어요. 까닭은 위에 있어요."
    # permission이 없으면 옛 앱 위에 덮어 설치되지 않는다. AndroidX가 앱에 넣는 자기만의 권한을 새 서명이 다시 선언하지 못한다.
    "$APKSIGNER" rotate --out "$LINEAGE.tmp" \
        --old-signer --ks "$old" --ks-key-alias androiddebugkey --ks-pass pass:android \
        --set-installed-data true --set-shared-uid false --set-permission true --set-rollback false --set-auth false \
        --new-signer --ks "$KEY.tmp" --ks-key-alias $ALIAS --ks-pass env:PASS || die "옛 열쇠에서 넘어오는 증명을 만들지 못했어요. 까닭은 위에 있어요."
    mv "$LINEAGE.tmp" "$LINEAGE"
    mv "$KEY.tmp" "$KEY"
    if command -v pbcopy >/dev/null; then printf '' | pbcopy; fi
    echo "만들었어요: $KEY"
    echo "이 파일과 $LINEAGE 을 다른 곳(USB, 비밀번호 관리자의 첨부 파일)에도 복사해 두세요."
}

sign() {
    local in=$1 out=$2
    [[ -f $KEY ]] || die "열쇠가 없어요. 만든 적이 없으면 new-key로 만들고, 만들었으면 복사해 둔 것을 여기에 두세요: $KEY"
    [[ -f $LINEAGE ]] || die "옛 열쇠에서 넘어온 증명이 없어요. 복사해 둔 것을 여기에 두세요: $LINEAGE"
    [[ -f $in ]] || die "APK가 없어요: $in"
    [[ ! -e $out ]] || die "이미 있어요: $out"
    ask "비밀번호 관리자에서 서명 열쇠의 비밀번호를 붙여 넣고 Enter: "
    # 33이 기본값이라, 31과 32에서도 새 열쇠를 쓰게 한다. 지원하는 가장 낮은 버전이 31이라 v3만 있으면 된다.
    "$APKSIGNER" sign --ks "$KEY" --ks-key-alias $ALIAS --ks-pass env:PASS --lineage "$LINEAGE" --rotation-min-sdk-version 28 \
        --v1-signing-enabled false --v2-signing-enabled false --v3-signing-enabled true --v4-signing-enabled false --out "$out" "$in" || { rm -f "$out"; die "서명하지 못했어요. 비밀번호가 맞는지 보세요."; }
    "$APKSIGNER" verify "$out" || { rm -f "$out"; die "서명을 확인하지 못했어요."; }
    echo "서명했어요: $out"
    echo "APK SHA-256:    $(shasum -a 256 "$out" | cut -d' ' -f1)"
    echo "인증서 SHA-256: $(fingerprint "$out")"
}

case "${1:-}" in
    new-key) [[ $# == 2 ]] || die "사용법: sign-release.sh new-key <옛 열쇠.keystore>"; new_key "$2" ;;
    sign) [[ $# == 3 ]] || die "사용법: sign-release.sh sign <mailbox.apk> <나올.apk>"; sign "$2" "$3" ;;
    *) sed -n '2,4p' "$0"; exit 2 ;;
esac
