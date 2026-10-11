# syntax=docker/dockerfile:1
#
# One build stage for the whole Maven reactor (the modules depend on newsreel-common), then one
# small runtime image per deployable. Build a single image with --target, or let
# docker-compose.yml build both. See ADR-0021 and ADR-0034.

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
# The POMs first, and the dependencies they name in a layer of their own: it's reused until a
# POM changes, locally and from CI's build cache, so a code change downloads nothing (ADR-0066).
# Our own modules aren't downloadable, so they're excluded; anything missed is fetched below.
COPY pom.xml .
COPY newsreel-common/pom.xml newsreel-common/
COPY kafka-producer/pom.xml kafka-producer/
COPY stream-processor/pom.xml stream-processor/
COPY read-api/pom.xml read-api/
COPY eval/pom.xml eval/
RUN mvn -B -q dependency:go-offline -DexcludeGroupIds=com.newsreel
COPY . .
# Tests run in `mvn clean install` on the host and in CI; the image build only packages the
# deployed modules (and newsreel-common, which they use): eval is never in an image.
RUN mvn -B -q -DskipTests -pl stream-processor,kafka-producer,read-api -am \
        package dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/lib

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
RUN chown -R app:app /app
USER app
# Main class; docker-compose.yml overrides it per service.
CMD ["ActorConsumer"]

# ---------------------------------------------------------------------------------------
FROM runtime AS kafka-producer
COPY --from=build /src/kafka-producer/target/kafka-producer-*.jar app/
COPY --from=build /src/kafka-producer/target/lib/ lib/
RUN chown -R app:app /app
USER app
CMD ["ProducerApplication"]

# ---------------------------------------------------------------------------------------
# Read API and page (ADR-0043): a Spring Boot app, run from its thin jar + dependencies like
# the other images. Binds 0.0.0.0 inside the container; Compose publishes it
# on the host's 127.0.0.1 only.
FROM runtime AS read-api
COPY --from=build /src/read-api/target/read-api-*.jar app/
COPY --from=build /src/read-api/target/lib/ lib/
RUN chown -R app:app /app
USER app
ENV SERVER_ADDRESS=0.0.0.0 MANAGEMENT_SERVER_ADDRESS=0.0.0.0 OPS_ADDRESS=0.0.0.0
EXPOSE 8080 8082
CMD ["readapi.ReadApiApplication"]
