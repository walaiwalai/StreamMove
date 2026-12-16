#!/bin/sh
set -eu

BRANCH=${1:-test}
TARGET=${2:-all}
case "$TARGET" in
    all|alist) ;;
    *) printf 'Unknown deployment target: %s\n' "$TARGET" >&2; exit 2 ;;
esac

PROJECT_DIR=/home/admin/StreamMove
DOCKERFILE="$PROJECT_DIR/Dockerfile"
DOCKER_COMPOSE_FILE="$PROJECT_DIR/docker-compose.yml"

# 兼容服务器原有 docker-compose 与新版 Compose 插件。
compose() {
    if docker compose version >/dev/null 2>&1; then
        docker compose -f "$DOCKER_COMPOSE_FILE" "$@"
    else
        docker-compose -f "$DOCKER_COMPOSE_FILE" "$@"
    fi
}

cd "$PROJECT_DIR"
git fetch origin "$BRANCH"
git checkout "$BRANCH"
git pull --ff-only origin "$BRANCH"

# 保留服务名 alist，兼容已有的 WebDAV 和应用配置。
if [ "$TARGET" = alist ]; then
    compose up -d --no-deps alist
    # 独立验证实例不能刷新线上缓存。网关重启后旧登录令牌失效。
    if [ "${NETDISK_CONTAINER_NAME:-alist}" = alist ] && [ -n "$(compose ps -q stream-move)" ]; then
        # 旧版 curl 不支持 --retry-all-errors，网关刚启动时也可能重置连接。
        retries=15
        until curl -fsS --max-time 5 http://127.0.0.1:5244/api/public/settings >/dev/null; do
            [ "$retries" -gt 0 ] || exit 1
            retries=$((retries - 1))
            sleep 2
        done
        result=$(curl -fsS --max-time 30 -H 'Content-Type: application/json' \
            -d '{"token":"sys-refresh"}' http://127.0.0.1:8080/api/sys/refresh)
        [ "$result" = ok ] || { echo 'StreamMove cache refresh failed' >&2; exit 1; }
        echo 'StreamMove cache refreshed'
    fi
    exit 0
fi

mvn clean
mvn package
docker build -t stream-move:latest -f "$DOCKERFILE" "$PROJECT_DIR"
compose up -d
