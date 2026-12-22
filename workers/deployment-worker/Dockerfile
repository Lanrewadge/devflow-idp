# Built from the repository root, like the Terraform worker; the cache mount keeps Maven downloads between builds
FROM eclipse-temurin:25-jdk-alpine AS build
WORKDIR /src
COPY workers/deployment-worker/.mvn .mvn
COPY workers/deployment-worker/mvnw workers/deployment-worker/pom.xml ./
COPY workers/deployment-worker/src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp package -DskipTests \
    && java -Djarmode=tools -jar target/deployment-worker-*.jar extract --destination /out

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S app && adduser -S -G app app \
    && mkdir -p /tmp/devflow-gitops && chown app:app /tmp/devflow-gitops
WORKDIR /app
COPY --from=build --chown=app:app /out ./
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60"
EXPOSE 8082
ENTRYPOINT ["java", "-jar", "deployment-worker-0.0.1-SNAPSHOT.jar"]
