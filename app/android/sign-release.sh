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
    [[ ! -e $KEY && ! -e $LINEAGE ]] || die "이미 만들었어요. 다시 만들면 이미 나눠 준 앱을 업데이트할 수 없어요: $HOME_DIR"
    mkdir -p "$HOME_DIR"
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
        -dname "CN=Thyrida" -storepass:env PASS -keypass:env PASS 2>/dev/null
    "$APKSIGNER" rotate --out "$LINEAGE.tmp" \
        --old-signer --ks "$old" --ks-key-alias androiddebugkey --ks-pass pass:android \
        --set-installed-data true --set-shared-uid false --set-permission false --set-rollback false --set-auth false \
        --new-signer --ks "$KEY.tmp" --ks-key-alias $ALIAS --ks-pass env:PASS
    mv "$KEY.tmp" "$KEY"
    mv "$LINEAGE.tmp" "$LINEAGE"
    if command -v pbcopy >/dev/null; then printf '' | pbcopy; fi
    echo "만들었어요: $KEY"
    echo "이 파일과 $LINEAGE 을 다른 곳(USB, 비밀번호 관리자의 첨부 파일)에도 복사해 두세요."
}

sign() {
    local in=$1 out=$2
    [[ -f $KEY && -f $LINEAGE ]] || die "먼저 new-key로 열쇠를 만드세요."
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
