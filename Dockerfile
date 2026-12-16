FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradle gradle
COPY gradlew settings.gradle build.gradle ./
COPY server/src server/src
RUN sh gradlew --no-daemon --max-workers=2 :server:bootJar

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/server/build/libs/sync-server.jar server.jar
RUN mkdir /data && chown 10001:10001 /data
ENV SERVER_ADDRESS=0.0.0.0 SYNC_SERVER_HOME=/data/state
EXPOSE 8787
USER 10001:10001
ENTRYPOINT ["java","-jar","/app/server.jar"]
