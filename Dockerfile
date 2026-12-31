# Use exactly the JAR verified by Maven, locally and in CI.
FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
LABEL org.opencontainers.image.source="https://github.com/tarun-karn/FlashBook"
WORKDIR /app
COPY target/flashbook-*.jar /app/flashbook.jar
ENV SERVER_ADDRESS=0.0.0.0 \
    LOGGING_STRUCTURED_FORMAT_CONSOLE=logstash \
    SPRING_MAIN_BANNER_MODE=off
USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=6s --start-period=45s --retries=3 \
    CMD wget -q -T 5 -O /dev/null http://127.0.0.1:8080/actuator/health/readiness || exit 1
ENTRYPOINT ["java", "-jar", "/app/flashbook.jar"]
