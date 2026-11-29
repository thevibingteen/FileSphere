# =====================================================================
# Stage 1 -- BUILD: compile the project into one runnable .jar
# =====================================================================
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build

# Copy only pom.xml first so Docker can cache the downloaded dependencies.
# Re-downloading them on every code change would make builds very slow.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
# Tests run in CI (GitHub Actions); skipping them here keeps image builds fast.
RUN mvn -B -q -DskipTests package

# =====================================================================
# Stage 2 -- RUN: a small image that contains only Java + our jar
# =====================================================================
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

# Security: never run the app as root inside the container.
RUN addgroup -S cloudvault && adduser -S cloudvault -G cloudvault
COPY --from=build /build/target/cloudvault-*.jar app.jar
USER cloudvault

ENV SPRING_PROFILES_ACTIVE=prod \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD wget -qO- http://localhost:8080/api/health || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
