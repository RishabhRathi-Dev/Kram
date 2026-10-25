FROM maven:3.9.12-eclipse-temurin-25 AS build
WORKDIR /source
COPY . .
RUN mvn -B -ntp -pl kram-server -am -DskipTests package

FROM eclipse-temurin:25-jre
WORKDIR /app
RUN groupadd --system kram && useradd --system --gid kram --home-dir /app kram
COPY --from=build --chown=kram:kram /source/kram-server/target/kram-server-1.0.0-SNAPSHOT.jar /app/kram.jar
COPY --from=build --chown=kram:kram /source/kram-server/target/lib/ /app/lib/
USER kram
EXPOSE 8443
ENTRYPOINT ["java", "-cp", "/app/kram.jar:/app/lib/*"]
CMD ["io.kram.server.KramServerMain"]
