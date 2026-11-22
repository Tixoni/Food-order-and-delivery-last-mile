# Сервис платежей на Java (ООП-реализация, ветка impl/java).
# Контекст сборки — папка apps/payment.

FROM maven:3.9.11-eclipse-temurin-21 AS builder

WORKDIR /build
COPY pom.xml ./
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre

WORKDIR /app
COPY --from=builder /build/target/payment-java-all.jar ./payment.jar

RUN useradd --system --uid 10002 payment
USER payment

EXPOSE 3003

HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=5 \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/3003 && printf 'GET /health HTTP/1.0\\r\\n\\r\\n' >&3 && grep -q '200' <&3"]

CMD ["java", "-jar", "/app/payment.jar"]
