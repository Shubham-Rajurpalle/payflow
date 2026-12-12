# One image that holds the API AND the dashboard. Build:   docker build -t payforge .
# Run: needs a Postgres and a Redis and the environment variables in .env.example (or docs/deploy.md).

# ---- 1. build the dashboard (React) ----
FROM node:24-alpine AS dashboard
WORKDIR /dash
COPY dashboard/package.json dashboard/package-lock.json ./
RUN npm ci
COPY dashboard/ ./
RUN npm run build

# ---- 2. build the application (Maven) ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -ntp dependency:go-offline
COPY src src
# The built dashboard goes into the jar's static folder; Spring serves it from "/".
COPY --from=dashboard /dash/dist src/main/resources/static
# Tests run in CI (they need Docker for Testcontainers); the image build only packages.
RUN ./mvnw -B -ntp -DskipTests package && mv target/payforge-*.jar app.jar

# ---- 3. run (small image, no compiler, not root) ----
FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S app -G app
USER app
WORKDIR /app
COPY --from=build /app/app.jar app.jar
# Memory: take at most 70 % of the container's RAM for the heap (the rest is thread stacks, metaspace, buffers).
# SerialGC + small stacks suit a 512 MB container; -XX:+ExitOnOutOfMemoryError lets the platform restart a dead JVM.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -Xss512k -XX:+ExitOnOutOfMemoryError" \
    TZ=UTC
EXPOSE 8080
# exec: the JVM becomes PID 1 and receives SIGTERM, so the graceful shutdown works.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
