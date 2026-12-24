# 저장소 맨 위에서: ./gradlew :server:installDist && docker build -f infra/Dockerfile -t mailbox .
FROM eclipse-temurin:21-jre
COPY server/build/install/server /app
# msgctl update가 여기서 꺼내 자기 자신을 바꾼다.
COPY --chmod=755 infra/msgctl /app/msgctl
ARG VERSION=dev
LABEL org.opencontainers.image.version=$VERSION org.opencontainers.image.licenses=AGPL-3.0-only
USER 1000:1000
WORKDIR /tmp
ENV JAVA_OPTS="-Xmx384m -XX:-HeapDumpOnOutOfMemoryError -XX:+ExitOnOutOfMemoryError -XX:ErrorFile=/dev/null"
EXPOSE 8443
ENTRYPOINT ["/app/bin/server"]
CMD ["run", "/data", "8443"]
