# Built from the repository root so the image carries the Terraform modules it runs
FROM eclipse-temurin:25-jdk-alpine AS build
WORKDIR /src
COPY workers/terraform-worker/.mvn .mvn
COPY workers/terraform-worker/mvnw workers/terraform-worker/pom.xml ./
RUN ./mvnw -B -ntp dependency:go-offline
COPY workers/terraform-worker/src src
RUN ./mvnw -B -ntp package -DskipTests \
    && java -Djarmode=tools -jar target/terraform-worker-*.jar extract --destination /out

FROM hashicorp/terraform:1.17.3 AS terraform

FROM eclipse-temurin:25-jre-alpine
COPY --from=terraform /bin/terraform /usr/local/bin/terraform
RUN addgroup -S app && adduser -S -G app app \
    && mkdir -p /tmp/devflow-jobs /plugin-cache && chown app:app /tmp/devflow-jobs /plugin-cache
WORKDIR /app
COPY --from=build --chown=app:app /out ./
COPY --chown=app:app infrastructure/terraform /opt/devflow/terraform
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60" \
    TF_PLUGIN_CACHE_DIR=/plugin-cache
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "terraform-worker-0.0.1-SNAPSHOT.jar"]
