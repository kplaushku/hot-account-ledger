FROM eclipse-temurin:23.0.2_7-jdk-alpine AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -q -DskipTests package && cp target/hot-account-ledger-*.jar /ledger.jar

FROM eclipse-temurin:23.0.2_7-jre-alpine
COPY --from=build /ledger.jar /ledger.jar
USER nobody
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/ledger.jar"]
