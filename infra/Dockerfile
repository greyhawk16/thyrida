# 저장소 맨 위에서: ./gradlew :server:installDist && docker build -f infra/Dockerfile -t mailbox .
# 21-jre의 2026년 12월 25일 이미지. 서버 버전을 올릴 때 새 해시로 바꿔 보안 업데이트를 받는다.
FROM eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
COPY server/build/install/server /app
# msgctl update가 여기서 꺼내, 달라진 곳을 보여 주고 허락을 받은 뒤 자기 자신을 바꾼다.
COPY --chmod=755 infra/msgctl /app/msgctl
ARG VERSION=dev
LABEL org.opencontainers.image.version=$VERSION org.opencontainers.image.licenses=AGPL-3.0-only
# 앱의 설정 화면에 보이는 서버 버전.
ENV MAILBOX_VERSION=$VERSION
USER 1000:1000
WORKDIR /tmp
ENV JAVA_OPTS="-Xmx384m -XX:-HeapDumpOnOutOfMemoryError -XX:+ExitOnOutOfMemoryError -XX:ErrorFile=/dev/null"
EXPOSE 8443
ENTRYPOINT ["/app/bin/server"]
CMD ["run", "/data", "8443"]
