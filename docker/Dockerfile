FROM rust:1.88.0-bookworm AS console
RUN rustup target add wasm32-unknown-unknown && cargo install trunk --version 0.21.14 --locked
WORKDIR /source
COPY kram-console/ kram-console/
COPY examples/ examples/
WORKDIR /source/kram-console
RUN trunk build --release --locked

FROM maven:3.9.12-eclipse-temurin-25 AS build
WORKDIR /source
COPY . .
COPY --from=console /source/kram-console/dist/ kram-console/dist/
RUN mvn -B -ntp -Pconsole -Dconsole.skipBuild=true -pl kram-server -am -DskipTests package

FROM eclipse-temurin:25-jre
WORKDIR /app
RUN groupadd --system kram && useradd --system --gid kram --home-dir /app kram
COPY --from=build --chown=kram:kram /source/kram-server/target/kram-server-1.0.0-SNAPSHOT.jar /app/kram.jar
COPY --from=build --chown=kram:kram /source/kram-server/target/lib/ /app/lib/
USER kram
EXPOSE 8443
ENTRYPOINT ["java", "-cp", "/app/kram.jar:/app/lib/*"]
CMD ["io.kram.server.KramServerMain"]
