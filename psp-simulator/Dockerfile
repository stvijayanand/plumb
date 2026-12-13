# The PSP simulator image, built from the repository root (compose.yaml does this):
#   docker build -f psp-simulator/Dockerfile -t plumb/psp-simulator .
# One image runs as PSP A and PSP B; each instance is configured by environment
# (see psp-simulator/README.md).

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
RUN ./gradlew --no-daemon :psp-simulator:bootJar

FROM eclipse-temurin:21-jre
# For the Compose health check.
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /src/psp-simulator/build/libs/psp-simulator.jar /app/psp-simulator.jar
# The default port. Compose sets SERVER_PORT per instance (8081, 8082) and maps it.
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/psp-simulator.jar"]
