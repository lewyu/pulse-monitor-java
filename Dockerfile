# Pulse · Java 版
#
# Web 层（面板）容器。采集器需要看到宿主机进程，容器内采集没有意义，
# 所以采集器在宿主机上跑（见 deploy/pulse-collector.service），
# 容器只负责配置、告警、历史与页面。
#
#   docker build -t pulse-web:2.0 .
#   docker run -d -p 8777:8777 -e PULSE_TOKEN=your-token \
#     -v $(pwd)/data:/data pulse-web:2.0
#   # 宿主机采集器推送：
#   java -jar pulse-collector.jar --push-to http://127.0.0.1:8777 --token your-token

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml ./
COPY pulse-core/pom.xml pulse-core/
COPY pulse-collector/pom.xml pulse-collector/
COPY pulse-web/pom.xml pulse-web/
RUN mvn -B -q dependency:go-offline
COPY . .
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/pulse-web/target/pulse-web.jar /app/pulse-web.jar
ENV PULSE_CONFIG=/data/config.json
EXPOSE 8777
ENTRYPOINT ["java", "-jar", "/app/pulse-web.jar", "--host", "0.0.0.0"]
