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
    if command -v docker-compose >/dev/null 2>&1; then
        docker-compose -f "$DOCKER_COMPOSE_FILE" "$@"
    else
        docker compose -f "$DOCKER_COMPOSE_FILE" "$@"
    fi
}

cd "$PROJECT_DIR"
git fetch origin "$BRANCH"
git checkout "$BRANCH"
git pull --ff-only origin "$BRANCH"

# AList 修复沿用同一个部署入口，仅重建和更新该服务。
if [ "$TARGET" = alist ]; then
    compose build alist
    compose up -d --no-deps alist
    exit 0
fi

mvn clean
mvn package
docker build -t stream-move:latest -f "$DOCKERFILE" "$PROJECT_DIR"
compose up -d
