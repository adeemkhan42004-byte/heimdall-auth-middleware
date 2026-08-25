# =============================================================================
#  Heimdall - frictionless authentication middleware
#
#  Two stages: the build needs Maven and the whole dependency tree, the runtime
#  needs neither. Shipping the build image would mean shipping a compiler and a
#  package manager into production, which is both larger and more to attack.
# =============================================================================

# ----------------------------------------------------------------- build ----
FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /build

# Dependencies resolve from the POM alone, so copying it first means a source
# change does not re-download the tree. Only a POM change invalidates this.
COPY pom.xml .
RUN mvn -q -B dependency:go-offline

COPY src ./src

# Tests are NOT run here. They need a live Redis, which is a sibling container
# that does not exist during an image build - so running them would either fail
# or, worse, be quietly skipped by the @EnabledIf guard and give a green build
# that verified nothing. Tests run in CI and on a developer machine, where
# Redis is actually reachable.
RUN mvn -q -B -DskipTests package

# --------------------------------------------------------------- runtime ----
FROM eclipse-temurin:17-jre-alpine AS runtime

# Never root. A container process that is compromised should not also be
# privileged inside its own filesystem.
RUN addgroup -S heimdall && adduser -S heimdall -G heimdall

WORKDIR /app
COPY --from=build /build/target/*.jar app.jar
RUN chown -R heimdall:heimdall /app
USER heimdall

EXPOSE 8080

# Container-aware heap. Without MaxRAMPercentage the JVM sizes itself from the
# host's memory rather than the container limit, and is then killed by the
# cgroup for using what it was told it had.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC"

# The actuator already reports Redis connectivity, so the health check tests
# the thing that actually matters: whether this instance can serve a payment.
HEALTHCHECK --interval=15s --timeout=4s --start-period=40s --retries=3 \
    CMD wget -q -O- http://localhost:8080/actuator/health | grep -q '"status":"UP"' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
