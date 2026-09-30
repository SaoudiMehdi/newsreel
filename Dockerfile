# syntax=docker/dockerfile:1
#
# One build stage for the whole Maven reactor (the modules depend on imdb-common), then one
# small runtime image per deployable. Build a single image with --target, or let
# docker-compose.yml build both. See ADR-0021 and ADR-0034.

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
# Tests run in `mvn clean install` on the host and in CI; the image build only packages.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -DskipTests package dependency:copy-dependencies \
        -DincludeScope=runtime -DoutputDirectory=target/lib

# ---------------------------------------------------------------------------------------
# Shared runtime base: JRE 21, non-root user, classpath = the module jar + its dependencies.
FROM eclipse-temurin:21-jre AS runtime
RUN groupadd --system app && useradd --system --gid app --home-dir /app app
WORKDIR /app
# Container-sized heap; override per service with JAVA_TOOL_OPTIONS.
ENV JAVA_TOOL_OPTIONS="-Xmx256m"
ENTRYPOINT ["java", "-cp", "app/*:lib/*"]

# ---------------------------------------------------------------------------------------
FROM runtime AS stream-processor
COPY --from=build /src/stream-processor/target/stream-processor-*.jar app/
COPY --from=build /src/stream-processor/target/lib/ lib/
# config.properties uses paths relative to the module directory (CSV seed data,
# stopwords.txt), so the resources are laid out the same way under /app.
COPY stream-processor/src/main/resources/ src/main/resources/
RUN chown -R app:app /app
USER app
# Main class; docker-compose.yml overrides it per service.
CMD ["ActorConsumer"]

# ---------------------------------------------------------------------------------------
FROM runtime AS kafka-producer
COPY --from=build /src/kafka-producer/target/kafka-producer-*.jar app/
COPY --from=build /src/kafka-producer/target/lib/ lib/
COPY kafka-producer/src/main/resources/ src/main/resources/
RUN chown -R app:app /app
USER app
CMD ["ProducerApplication"]
