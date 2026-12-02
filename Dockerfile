# Build the Spring Boot executable JAR with Maven/Java 21 before building this image.
FROM eclipse-temurin:21-jre-noble
WORKDIR /app
ARG APP_JAR=target/support-0.0.1-SNAPSHOT.jar
COPY ${APP_JAR} /app/zhishu-support.jar
RUN mkdir -p /data/uploads && chown 10001:10001 /data/uploads
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/zhishu-support.jar"]
