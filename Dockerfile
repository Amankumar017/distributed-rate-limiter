# Multi-stage build.
#
# The build stage carries a full JDK plus Maven's dependency cache -- several
# hundred megabytes that have no purpose at runtime. Only the finished jar is
# copied into the runtime stage, so the shipped image contains a JRE and the
# application and nothing else. Smaller images pull faster and, more usefully,
# have a smaller attack surface: no compiler, no build tooling, no source.

FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /build

# Dependencies are resolved in their own layer, keyed only on pom.xml. Docker
# reuses that layer on every rebuild where dependencies did not change, so an
# ordinary source edit skips re-downloading the world. Copying src first would
# invalidate the cache on every single edit.
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw dependency:go-offline -B -q

COPY src src
# Tests run in CI against a real Redis; running them here would need one inside
# the build, and a build that silently skips its own integration tests is worse
# than one that never claimed to run them.
RUN ./mvnw package -DskipTests -B -q


FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# A container process running as root that escapes its namespace is root on the
# host. There is no reason for this application to have that.
RUN addgroup -S gatekeeper && adduser -S gatekeeper -G gatekeeper
USER gatekeeper

COPY --from=build --chown=gatekeeper:gatekeeper /build/target/*.jar app.jar

EXPOSE 8080

# Container memory limits are invisible to older JVMs, which size the heap from
# the host's RAM and get OOM-killed. Modern JVMs are container-aware, and this
# makes the intent explicit: use 75% of the container's limit, not the host's.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
