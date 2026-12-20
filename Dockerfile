# syntax=docker/dockerfile:1.7
# One multi-stage Dockerfile for every service: docker build --build-arg MODULE=reservation-service .
# MODULE is the folder name under services/.
ARG MODULE

FROM eclipse-temurin:21-jdk-alpine AS build
ARG MODULE
WORKDIR /src
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY config config
COPY libs/common/pom.xml libs/common/
COPY services/api-gateway/pom.xml services/api-gateway/
COPY services/movie-search-service/pom.xml services/movie-search-service/
COPY services/reservation-service/pom.xml services/reservation-service/
COPY services/notification-service/pom.xml services/notification-service/
COPY services/mock-payment-provider/pom.xml services/mock-payment-provider/
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B -pl services/${MODULE} -am dependency:go-offline -DskipTests || true
COPY libs/common/src libs/common/src
COPY services/${MODULE}/src services/${MODULE}/src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B -pl services/${MODULE} -am package -DskipTests \
    && cp services/${MODULE}/target/${MODULE}-*.jar /app.jar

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
