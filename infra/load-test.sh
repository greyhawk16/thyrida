#!/bin/bash
# t3.micro만큼만 쓰게 묶은 컨테이너에 100명이 함께 접속해 대화한다. Docker가 필요하다.
# 가입은 한꺼번에 몰릴 일이 없으므로 CPU 두 개로 하고, 대화는 여유분을 다 쓴 t3.micro처럼 하나의 20%로 묶어 잰다.
# 사용법: infra/load-test.sh [CPU 수] [초] [한 사람이 말하는 평균 간격(초)]
# 20명 방 여러 개로 재려면: ROOMS=5 infra/load-test.sh [CPU 수] [조건마다 잴 초] [한 방에서 글이 나오는 간격(밀리초)]...
set -euo pipefail
cd "$(dirname "$0")/.."
cpus=${1:-0.2}
seconds=${2:-60}
every=${3:-20}
./gradlew -q :server:installDist
docker build -q -f infra/Dockerfile -t mailbox:load . >/dev/null
data=$(mktemp -d)
chown 1000:1000 "$data" 2>/dev/null || chmod 777 "$data"
trap 'docker rm -f mailbox-load >/dev/null 2>&1 || true; rm -rf "$data"' EXIT
docker run -d --name mailbox-load --cpus 2 --memory 900m -p 127.0.0.1:18443:8443 -v "$data:/data" mailbox:load >/dev/null
for _ in $(seq 120); do curl -sk -o /dev/null --max-time 2 https://127.0.0.1:18443/ && break; sleep 1; done
classpath=$(./gradlew -q :app:harness:printClasspath 2>/dev/null | tail -1)
if [[ -n ${ROOMS:-} ]]; then
    trial=(mailbox.harness.RoomTrialKt "$data" 127.0.0.1:18443 "$seconds" "$ROOMS" "${@:3}")
    [[ $# -ge 3 ]] || trial+=(10000 5000 2500)
else
    trial=(mailbox.harness.CrowdTrialKt "$data" 127.0.0.1:18443 "$seconds" "$every")
fi
java -Dstdout.encoding=UTF-8 -cp "$classpath" "${trial[@]}" | while read -r line; do
    echo "$line"
    [[ $line != 둘씩* && $line != "방 준비"* ]] || docker update --cpus "$cpus" mailbox-load >/dev/null
    [[ $line != 둘씩* && $line != "방 준비"* && $line != 보낸* ]] || docker exec mailbox-load cat /proc/1/stat | awk '{ printf "서버가 지금까지 쓴 CPU: %.1f초\n", ($14 + $15) / 100 }'
done
docker stats --no-stream --format '서버: CPU {{.CPUPerc}}, 메모리 {{.MemUsage}}' mailbox-load
