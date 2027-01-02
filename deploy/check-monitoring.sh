#!/bin/sh
# Runs inside the application network, after the backend has passed its health check.
set -eu
query='(up{job="backend"} == 1) and on() (redis_up{job="redis"} == 1) and on() (up{job="video-analytics-worker"} == 1) and on() (time() - video_rank_asof_seconds{period="realtime"} < 60)'
for i in $(seq 1 24); do
    if curl -fsS --max-time 5 http://grafana:3000/api/health &&
       curl -fsSG --max-time 5 http://prometheus:9090/api/v1/query --data-urlencode "query=$query" |
           grep -q '"job":"backend"'; then
        exit 0
    fi
    sleep 5
done
curl -fsS --max-time 5 http://prometheus:9090/api/v1/targets
exit 1
