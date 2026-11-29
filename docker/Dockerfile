# syntax=docker/dockerfile:1.7
# One image recipe for every service: docker compose passes the service folder as SERVICE.

FROM eclipse-temurin:25-jdk AS build
ARG SERVICE
WORKDIR /build
COPY ${SERVICE}/ ./
# A Windows checkout can give mvnw Windows line endings and lose its execute bit.
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw
# The Maven repository is cached between builds, so the seven services download dependencies once.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -DskipTests package \
 && cp target/*.jar /build/app.jar

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /build/app.jar app.jar
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
