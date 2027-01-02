#!/bin/sh
# Jenkins supplies endpoints for the existing data services and a masked ClickHouse credential.
set -eu
: "${NETWORK_NAME:?}" "${BACKEND_IMAGE:?}" "${IMAGE_TAG:?}" "${KAFKA_BOOTSTRAP_SERVERS:?}"
: "${CLICKHOUSE_URL:?}" "${CLICKHOUSE_USER:?}" "${CLICKHOUSE_PASSWORD:?}"
name=video-analytics-worker
image="$BACKEND_IMAGE:$IMAGE_TAG"
docker pull "$image"
if docker container inspect "$name" >/dev/null 2>&1; then
    docker inspect -f '{{range $key, $value := .NetworkSettings.Networks}}{{println $key}}{{end}}' "$name" |
        grep -Fxq "$NETWORK_NAME" || { echo "Unexpected network for $name" >&2; exit 1; }
    docker stop -t 60 "$name"
    docker rm "$name"
fi
docker run -d --name "$name" --network "$NETWORK_NAME" --network-alias worker \
    --restart unless-stopped -e SPRING_PROFILES_ACTIVE=worker -e REDIS_HOST=redis \
    -e KAFKA_BOOTSTRAP_SERVERS -e CLICKHOUSE_URL -e CLICKHOUSE_USER -e CLICKHOUSE_PASSWORD \
    -e CLICKHOUSE_INITIALIZE -e RANKING_COVERAGE_START "$image"
for i in $(seq 1 24); do
    if docker run --rm --network "$NETWORK_NAME" curlimages/curl:8.10.1 \
        -fsS --max-time 6 http://worker:8082/actuator/health/readiness; then
        exit 0
    fi
    sleep 5
done
echo "Worker readiness failed. Check the worker logs before switching API producers." >&2
exit 1
