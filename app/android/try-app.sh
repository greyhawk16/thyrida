#!/bin/bash
# USB로 연결한 폰에 앱을 설치하고, 이 컴퓨터에서 시험용 서버와 자동으로 답하는 상대를 띄운다.
# `./gradlew :app:android:phoneTestKit`이 만든 폴더 안에서 실행한다. adb와 JDK 21 이상이 필요하다.
# Ctrl+C로 끝낸다. 서버 데이터는 이 폴더의 data에 남아 다시 실행하면 이어진다.
# 설치하는 app.apk는 USB 디버깅과 루팅을 막지 않는 시험용이다. 실제로 쓸 폰에는 mailbox.apk를 설치한다.
# 앱은 폰에 남는다. 지울 때: adb uninstall mailbox.app
set -euo pipefail
cd "$(dirname "$0")"
PORT=18081

command -v adb >/dev/null || { echo "adb가 없다"; exit 1; }
[[ $(adb devices | grep -c 'device$') == 1 ]] || { echo "USB 디버깅을 허용한 폰이 정확히 한 대 연결되어 있어야 한다"; adb devices; exit 1; }

if [[ ! -d data ]] && adb shell pm path mailbox.app 2>/dev/null | grep -q package:; then
    echo "이미 앱이 있고 이 폴더에서 설치한 것이 아니다. 시험용으로 덮어쓰지 않는다. 지울 때(대화도 지워진다): adb uninstall mailbox.app"; exit 1
fi
adb install -r -t app.apk
server=
trap '[[ -z $server ]] || kill "$server" 2>/dev/null; adb reverse --remove "tcp:$PORT" 2>/dev/null || true' EXIT
rm -f qr.html
java -cp "server/*" mailbox.harness.TryOutKt data "$PORT" "$PWD/qr.html" >try.log 2>&1 &
server=$!
for _ in $(seq 200); do [[ -s qr.html ]] && break; sleep 0.1; done
[[ -s qr.html ]] || { cat try.log; exit 1; }
adb reverse "tcp:$PORT" "tcp:$PORT"
echo "폰에서 앱을 직접 연다. QR: $PWD/qr.html"
if command -v open >/dev/null; then open qr.html; fi

# 케이블을 뺐다 꽂으면 연결이 풀리므로 다시 이어 준다.
while kill -0 "$server" 2>/dev/null; do
    sleep 3
    adb reverse "tcp:$PORT" "tcp:$PORT" >/dev/null 2>&1 || true
done
cat try.log
exit 1
