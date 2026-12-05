# coordinator/Dockerfile
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
COPY common common
COPY coordinator coordinator
COPY worker worker
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -pl coordinator -am package -DskipTests

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/coordinator/target/coordinator-*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]