# ==============================================================================
# Multi-stage Dockerfile for Enterprise Order, Inventory & Backoffice Portal
# Runtime: Java 17 + Spring Boot 4.2.0 (Layered JAR via -Djarmode=tools)
# ==============================================================================

# ------------------------------------------------------------------------------
# Stage 1: Build & Extract Spring Boot 4.2 Layers
# ------------------------------------------------------------------------------
FROM eclipse-temurin:17-jdk-alpine AS builder

WORKDIR /build

# Tách bước nạp Maven dependencies để tận dụng Docker layer cache khi chỉ sửa src/
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
# Chuẩn hóa CRLF -> LF trên Windows host để tránh lỗi thực thi mvnw trong container Linux
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw && ./mvnw dependency:go-offline -B

COPY src/ src/
# Chọn đúng 1 executable fat JAR duy nhất (bỏ qua -plain/-sources/-javadoc, fail-fast nếu khác 1 file)
RUN ./mvnw package -DskipTests -B && \
    set -- $(find target -maxdepth 1 -type f -name '*.jar' ! -name '*-plain.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar') && \
    test "$#" -eq 1 && \
    java -Djarmode=tools -jar "$1" extract --layers --launcher --destination extracted

# ------------------------------------------------------------------------------
# Stage 2: Minimal Non-Root JRE Runtime
# ------------------------------------------------------------------------------
FROM eclipse-temurin:17-jre-alpine

# Cài tzdata để đồng bộ múi giờ Asia/Ho_Chi_Minh với MySQL và Hibernate, tạo user non-root
RUN apk add --no-cache tzdata && \
    addgroup -S appgroup && \
    adduser -S appuser -G appgroup

WORKDIR /app

# Chép 4 layer từ ít thay đổi nhất -> hay thay đổi nhất để tối ưu rebuild cache
COPY --from=builder --chown=appuser:appgroup /build/extracted/dependencies/ ./
COPY --from=builder --chown=appuser:appgroup /build/extracted/spring-boot-loader/ ./
COPY --from=builder --chown=appuser:appgroup /build/extracted/snapshot-dependencies/ ./
COPY --from=builder --chown=appuser:appgroup /build/extracted/application/ ./

USER appuser

ENV TZ=Asia/Ho_Chi_Minh \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -XX:InitialRAMPercentage=50.0 -XX:+ExitOnOutOfMemoryError"

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=45s --retries=5 \
    CMD wget -q --spider http://127.0.0.1:8080/actuator/health/readiness || exit 1

# Dùng exec để JVM giữ PID 1 và nhận trực tiếp SIGTERM cho Spring Graceful Shutdown
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS org.springframework.boot.loader.launch.JarLauncher"]
