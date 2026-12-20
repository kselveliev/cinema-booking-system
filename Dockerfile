# syntax=docker/dockerfile:1.7
# One multi-stage Dockerfile for every service: docker build --build-arg MODULE=reservation-service .
ARG MODULE

FROM eclipse-temurin:21-jdk-alpine AS build
ARG MODULE
WORKDIR /src
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY config config
COPY common/pom.xml common/
COPY api-gateway/pom.xml api-gateway/
COPY movie-search-service/pom.xml movie-search-service/
COPY reservation-service/pom.xml reservation-service/
COPY notification-service/pom.xml notification-service/
COPY mock-payment-provider/pom.xml mock-payment-provider/
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B -pl ${MODULE} -am dependency:go-offline -DskipTests || true
COPY common/src common/src
COPY ${MODULE}/src ${MODULE}/src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B -pl ${MODULE} -am package -DskipTests \
    && cp ${MODULE}/target/${MODULE}-*.jar /app.jar

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /app.jar app.jar
USER app
# Heap is capped so the whole stack fits on a laptop; container memory limits are set in docker-compose.yml.
# G1 is explicit: in a small container JVM ergonomics pick SerialGC, whose full collections froze the mock
# provider for 3.4 s during a load test and tripped the payment circuit breaker (docs/LOAD_TESTING.md).
ENV JAVA_TOOL_OPTIONS="-XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
