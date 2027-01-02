#!/bin/sh
# Run from the Jenkins workspace. Docker may run on a different filesystem.
set -eu
: "${NETWORK_NAME:?}" "${PROMETHEUS_CONTAINER:?}" "${GRAFANA_CONTAINER:?}" "${GF_SECURITY_ADMIN_PASSWORD:?}"

exporter_image=oliver006/redis_exporter:v1.77.0
prometheus_image=prom/prometheus:v3.5.1
grafana_image=grafana/grafana:12.4.2

for image in "$exporter_image" "$prometheus_image" "$grafana_image"; do
    docker image inspect "$image" >/dev/null 2>&1 || docker pull "$image"
done
docker run --rm -i --entrypoint promtool "$prometheus_image" check config --syntax-only /dev/stdin < deploy/prometheus/prometheus.yml
docker run --rm -i --entrypoint promtool "$prometheus_image" check rules /dev/stdin < deploy/prometheus/video-alerts.yml

# Older deployments used an anonymous /prometheus volume. Keep its history.
prometheus_volume=prometheus_data
if docker container inspect "$PROMETHEUS_CONTAINER" >/dev/null 2>&1; then
    existing=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/prometheus"}}{{.Name}}{{end}}{{end}}' "$PROMETHEUS_CONTAINER")
    prometheus_volume=${existing:-prometheus_data}
fi

# Do not replace unrelated containers that happen to have the same names.
for name in redis-exporter "$PROMETHEUS_CONTAINER" "$GRAFANA_CONTAINER"; do
    if docker container inspect "$name" >/dev/null 2>&1; then
        docker inspect -f '{{range $key, $value := .NetworkSettings.Networks}}{{println $key}}{{end}}' "$name" |
            grep -Fxq "$NETWORK_NAME" || { echo "Unexpected network for $name" >&2; exit 1; }
    fi
done

for name in redis-exporter "$PROMETHEUS_CONTAINER" "$GRAFANA_CONTAINER"; do
    if docker container inspect "$name" >/dev/null 2>&1; then
        docker stop "$name"
        docker rm "$name"
    fi
done
docker run -d --name redis-exporter --network "$NETWORK_NAME" --restart unless-stopped \
    -e REDIS_ADDR=redis://redis:6379 "$exporter_image"

docker create --name "$PROMETHEUS_CONTAINER" --network "$NETWORK_NAME" --restart unless-stopped \
    -p 127.0.0.1:9090:9090 -v "$prometheus_volume:/prometheus" "$prometheus_image"
docker cp deploy/prometheus/prometheus.yml "$PROMETHEUS_CONTAINER:/etc/prometheus/prometheus.yml"
docker cp deploy/prometheus/video-alerts.yml "$PROMETHEUS_CONTAINER:/etc/prometheus/video-alerts.yml"
docker start "$PROMETHEUS_CONTAINER"

docker create --name "$GRAFANA_CONTAINER" --network "$NETWORK_NAME" --restart unless-stopped \
    -p 127.0.0.1:3000:3000 -v grafana_data:/var/lib/grafana \
    -e GF_SECURITY_ADMIN_PASSWORD -e GF_USERS_ALLOW_SIGN_UP=false "$grafana_image"
docker cp deploy/grafana/. "$GRAFANA_CONTAINER:/etc/grafana/"
docker start "$GRAFANA_CONTAINER"
