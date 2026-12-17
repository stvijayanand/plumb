# The payment orchestrator's image, built from the repository root (compose.yaml does this):
#   docker build -f orchestrator/Dockerfile -t plumb/orchestrator .
# Configured by environment: the database URL and the PSP URLs (see compose.yaml).

FROM eclipse-temurin:21-jdk AS build
# Trust any extra CA certificates in infra/docker/extra-ca (for HTTPS-inspecting
# antivirus or proxies; see the README there). Usually there are none.
COPY infra/docker/extra-ca/ /tmp/extra-ca/
RUN for cert in /tmp/extra-ca/*.pem /tmp/extra-ca/*.crt; do \
        [ -f "$cert" ] || continue; \
        keytool -importcert -noprompt -cacerts -storepass changeit \
            -alias "extra-$(basename "$cert")" -file "$cert"; \
    done
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon :orchestrator:bootJar

FROM eclipse-temurin:21-jre
# For the Compose health check.
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /src/orchestrator/build/libs/orchestrator.jar /app/orchestrator.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/orchestrator.jar"]
