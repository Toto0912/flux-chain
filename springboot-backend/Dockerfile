# 构建阶段
FROM maven:3.9.6-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn clean package -DskipTests

# 运行阶段
FROM eclipse-temurin:21-jre
WORKDIR /app
ENV JAVA_OPTS="-Xmx512m -Xms256m -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"
ENV LANG=en_US.UTF-8
ENV LANGUAGE=en_US:en
ENV LC_ALL=en_US.UTF-8

# 构建机可用 ubuntu_sources secret 或 UBUNTU_MIRROR 指定签名的 Ubuntu 镜像源，失败时自动回退。
ARG UBUNTU_MIRROR=
RUN --mount=type=secret,id=ubuntu_sources,target=/etc/apt/sources.list.d/ubuntu.sources \
    set -eu; \
    export DEBIAN_FRONTEND=noninteractive; \
    apt_opts="-o Acquire::http::Timeout=15 -o Acquire::https::Timeout=15 -o Acquire::Retries=1"; \
    try_install() { \
        rm -rf /var/lib/apt/lists/*; \
        if [ "$1" = "default" ]; then \
            apt-get update $apt_opts --error-on=any \
            && apt-get install $apt_opts -y --no-install-recommends fontconfig fonts-dejavu wget; \
        else \
            mirror="${1%/}/"; \
            mkdir -p /tmp/apt-sources; \
            sed "s|^URIs:.*|URIs: ${mirror}|" /etc/apt/sources.list.d/ubuntu.sources > /tmp/apt-sources/ubuntu.sources; \
            apt-get update -o Dir::Etc::SourceList=/dev/null -o Dir::Etc::SourceParts=/tmp/apt-sources $apt_opts --error-on=any \
            && apt-get install -o Dir::Etc::SourceList=/dev/null -o Dir::Etc::SourceParts=/tmp/apt-sources $apt_opts -y --no-install-recommends fontconfig fonts-dejavu wget; \
        fi; \
    }; \
    if [ -n "${UBUNTU_MIRROR}" ]; then \
        candidates="${UBUNTU_MIRROR} http://azure.archive.ubuntu.com/ubuntu/ http://mirror.rackspace.com/ubuntu/ default"; \
    else \
        candidates="default http://azure.archive.ubuntu.com/ubuntu/ http://mirror.rackspace.com/ubuntu/"; \
    fi; \
    ok=0; \
    seen=""; \
    for src in $candidates; do \
        key="${src%/}"; \
        case " $seen " in *" $key "*) continue ;; esac; \
        seen="$seen $key"; \
        if try_install "$src"; then ok=1; break; fi; \
    done; \
    rm -rf /tmp/apt-sources; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*; \
    test "$ok" -eq 1

COPY --from=build /app/target/*.jar app.jar
EXPOSE 6365

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
