# ===========================================================================
# livebid 后端通用 Dockerfile（阶段5-4 容器化）
# ===========================================================================
# 8 个服务共用本文件：JAR_FILE 由 docker-compose.yml 的 build.args 传入，例如
#   docker build --build-arg JAR_FILE=livebid-user/target/livebid-user-0.0.1-SNAPSHOT.jar .
# 前置：先在宿主机 mvn package 产出 8 个可执行 jar（镜像内不重复编译，离线可构建）。
#
# 分层缓存：Boot 4 的 tools 模式（java -Djarmode=tools ... extract --layers）产出四层目录，
# 但布局与 Boot 3 不同（实测 4.0.6）：
#   dependencies/lib/*.jar          第三方依赖（变动最少）
#   spring-boot-loader/             空（Boot 4 无嵌套 jar loader 层）
#   snapshot-dependencies/          空（无 SNAPSHOT 第三方依赖）
#   application/app.jar             thin jar（MANIFEST Main-Class=业务主类，Class-Path 指向 lib/）
#   application/lib/*.jar           内部模块（livebid-common/api/auth/migration/web-support）
# COPY 顺序从「最不容易变」到「最常变」，改业务代码只重建最上层 application。
# 入口直接 java -jar /app/app.jar（不是 Boot 3 的 JarLauncher：thin jar 主类是业务类）。
#
# 基础镜像 eclipse-temurin:21-jre 与 Boot 4.0.6 / Java 21 对齐；前缀走国内镜像站（与 infra 其它镜像一致）。
# 非 root 运行（livebid 用户）；预建 /app/uploads 给 livebid-file 挂卷。
# JVM 参数（-Xmx / 时区）通过 compose 的 JAVA_TOOL_OPTIONS 注入，镜像不写死。
# ===========================================================================
FROM docker.m.daocloud.io/library/eclipse-temurin:21-jre AS builder

ARG JAR_FILE
WORKDIR /build
COPY ${JAR_FILE} app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --destination extracted

FROM docker.m.daocloud.io/library/eclipse-temurin:21-jre

# /home/livebid/logs/nacos：nacos-client 自带 logback 往 ${user.home}/logs/nacos 写
# config.log/naming.log；不建目录每次启动会报 FileNotFoundException（ERROR 噪音）。
RUN groupadd --system livebid \
    && useradd --system --gid livebid --home-dir /home/livebid --shell /usr/sbin/nologin livebid \
    && mkdir -p /app/uploads /home/livebid/logs/nacos \
    && chown -R livebid:livebid /app /home/livebid

WORKDIR /app
USER livebid

COPY --from=builder --chown=livebid:livebid /build/extracted/dependencies/ ./
COPY --from=builder --chown=livebid:livebid /build/extracted/spring-boot-loader/ ./
COPY --from=builder --chown=livebid:livebid /build/extracted/snapshot-dependencies/ ./
COPY --from=builder --chown=livebid:livebid /build/extracted/application/ ./

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
