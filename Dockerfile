# --- Stage Builder ---
FROM maven:3.9.6-eclipse-temurin-21 AS builder

WORKDIR /app

# Copy pom.xml and download dependencies (for layer caching)
COPY pom.xml .
RUN mvn dependency:go-offline -B

# Copy source code
COPY src ./src

# Build the application
RUN mvn package -DskipTests

# --- Stage Production ---
FROM eclipse-temurin:21-jre-jammy AS production

WORKDIR /app

# Create a non-root user for security
RUN apt-get update && apt-get install -y --no-install-recommends wget && \
    rm -rf /var/lib/apt/lists/* && \
    groupadd --system spring && useradd --system --gid spring --create-home spring

# Create uploads directory and change ownership of /app to spring
RUN mkdir -p /app/uploads && chown -R spring:spring /app

USER spring

# Copy the jar from builder stage
COPY --chown=spring:spring --from=builder /app/target/*.jar app.jar

# Expose the application port
EXPOSE 8080

# Environment defaults matching application.properties
ENV ACTIVE_PROFILE=docker \
    POSTGRES_HOST=postgres \
    POSTGRES_PORT=5432 \
    POSTGRES_DB=ott_chat \
    POSTGRES_USER=ott_user \
    POSTGRES_PASSWORD=ott_password

# Healthcheck against HealthCheckController (/healthz)
HEALTHCHECK --interval=30s --timeout=5s --start-period=180s --retries=3 \
  CMD wget --no-verbose --tries=1 --spider http://localhost:8080/healthz || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
