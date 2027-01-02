pipeline {
    agent any

    parameters {
        string(name: 'KAFKA_BOOTSTRAP_SERVERS', defaultValue: 'kafka:9093', description: 'API 和 Worker 均可访问的现有 Kafka')
        string(name: 'CLICKHOUSE_URL', defaultValue: 'http://clickhouse:8123', description: 'Worker 使用的 ClickHouse HTTP 地址')
        string(name: 'CLICKHOUSE_USER', defaultValue: 'analytics', description: 'ClickHouse 用户')
        booleanParam(name: 'CLICKHOUSE_INITIALIZE', defaultValue: true, description: '首次创建方案 A 表，已有表可关闭')
        string(name: 'RANKING_COVERAGE_START', defaultValue: '', description: '完整采集起点，UTC ISO 8601，留空按首次运行记录确定')
    }

    environment {
        SERVER_HOST = '192.210.161.144'
        DOCKERHUB_NAMESPACE = 'zefengqiu'

        NETWORK_NAME = 'image-exhibition-net'
        BACKEND_CONTAINER = 'backend'
        FRONTEND_CONTAINER = 'frontend'
        MONGO_CONTAINER = 'mongo'
        REDIS_CONTAINER = 'image-exhibition-redis'
        PROMETHEUS_CONTAINER = 'prometheus'
        GRAFANA_CONTAINER = 'grafana'

        BACKEND_IMAGE = 'zefengqiu/image-exhibition-backend'
        FRONTEND_IMAGE = 'zefengqiu/image-exhibition-frontend'
        IMAGE_TAG = "${BUILD_NUMBER}"

        DOCKER_HOST = 'unix:///var/run/docker.sock'
        DOCKER_TLS_VERIFY = ''
        DOCKER_CERT_PATH = ''
    }

    stages {
        stage('Checkout') {
            steps {
                git credentialsId: 'github-token',
                    url: 'https://github.com/zefengqiu1/ImageExhibition.git',
                    branch: 'movie'
            }
        }

        stage('Build Backend') {
            steps {
                sh './mvnw clean package'
            }
        }

        stage('Build Frontend') {
            steps {
                sh '''
                    docker run --rm \
                        --volumes-from jenkins \
                        -w "$PWD/video_exhibition" \
                        node:20-alpine \
                        sh -c "if [ -f package-lock.json ]; then npm ci; else npm install; fi && CI=true npm test -- --watchAll=false --runInBand && npm run build"
                '''
            }
        }

        stage('Docker Build') {
            steps {
                sh '''
                    docker build -t "$BACKEND_IMAGE:$IMAGE_TAG" -t "$BACKEND_IMAGE:latest" .
                    docker build -t "$FRONTEND_IMAGE:$IMAGE_TAG" -t "$FRONTEND_IMAGE:latest" video_exhibition
                '''
            }
        }

        stage('Docker Push') {
            steps {
                withCredentials([usernamePassword(
                    credentialsId: 'dockerhub-credentials',
                    usernameVariable: 'DOCKERHUB_USERNAME',
                    passwordVariable: 'DOCKERHUB_PASSWORD'
                )]) {
                    sh '''
                        echo "$DOCKERHUB_PASSWORD" | docker login -u "$DOCKERHUB_USERNAME" --password-stdin
                        docker push "$BACKEND_IMAGE:$IMAGE_TAG"
                        docker push "$BACKEND_IMAGE:latest"
                        docker push "$FRONTEND_IMAGE:$IMAGE_TAG"
                        docker push "$FRONTEND_IMAGE:latest"
                    '''
                }
            }
        }

        stage('Prepare Runtime') {
            steps {
                sh '''
                    docker network inspect "$NETWORK_NAME" >/dev/null 2>&1 || docker network create "$NETWORK_NAME"

                    docker ps -a --format '{{.Names}}' | grep -qx "$MONGO_CONTAINER" || \\
                    docker run -d \\
                        --name "$MONGO_CONTAINER" \\
                        --network "$NETWORK_NAME" \\
                        -p 27017:27017 \\
                        -v mongo_data:/data/db \\
                        mongo:latest
                    docker start "$MONGO_CONTAINER" >/dev/null 2>&1 || true

                    if docker container inspect "$REDIS_CONTAINER" >/dev/null 2>&1; then
                        docker start "$REDIS_CONTAINER"
                    else
                        docker run -d --name "$REDIS_CONTAINER" --network "$NETWORK_NAME" --network-alias redis \\
                            --restart unless-stopped -v image_exhibition_redis_data:/data \\
                            redis:alpine3.22 redis-server --appendonly yes
                    fi
                    for i in $(seq 1 30); do
                        if docker exec "$REDIS_CONTAINER" redis-cli ping | grep -qx PONG; then
                            break
                        fi
                        [ "$i" -lt 30 ] || exit 1
                        sleep 1
                    done
                '''
            }
        }

        stage('Deploy Video Analytics Worker') {
            steps {
                withCredentials([string(credentialsId: 'clickhouse-password', variable: 'CLICKHOUSE_PASSWORD')]) {
                    sh 'sh deploy/worker.sh'
                }
            }
        }

        stage('Deploy Monitoring') {
            steps {
                withCredentials([string(credentialsId: 'grafana-admin-password', variable: 'GF_SECURITY_ADMIN_PASSWORD')]) {
                    sh 'sh deploy/monitoring.sh'
                }
            }
        }

        stage('Deploy Application') {
            steps {
                sh '''
                    docker pull "$BACKEND_IMAGE:$IMAGE_TAG"
                    docker pull "$FRONTEND_IMAGE:$IMAGE_TAG"

                    docker rm -f "$BACKEND_CONTAINER" || true
                    docker rm -f "$FRONTEND_CONTAINER" || true

                    docker run -d \\
                        --name "$BACKEND_CONTAINER" \\
                        --network "$NETWORK_NAME" \\
                        -p 8081:8081 \\
                        -e REDIS_HOST=redis \\
                        -e KAFKA_BOOTSTRAP_SERVERS \\
                        -e SPRING_PROFILES_ACTIVE=prod-lite \\
                        -e MONGO_URI="mongodb://$MONGO_CONTAINER:27017/imageurl" \\
                        "$BACKEND_IMAGE:$IMAGE_TAG"

                    docker run -d \\
                        --name "$FRONTEND_CONTAINER" \\
                        --network "$NETWORK_NAME" \\
                        -p 80:80 \\
                        -p 443:443 \\
                        "$FRONTEND_IMAGE:$IMAGE_TAG"
                '''
            }
        }

        stage('Smoke Check') {
            steps {
                sh '''
                    for i in $(seq 1 24); do
                        if docker run --rm --network "$NETWORK_NAME" curlimages/curl:8.10.1 \
                            curl -fsS http://backend:8081/actuator/health/readiness; then
                            break
                        fi

                        if [ "$i" = "24" ]; then
                            docker ps -a --filter "name=^/$BACKEND_CONTAINER$"
                            docker logs --tail=200 "$BACKEND_CONTAINER" || true
                            exit 1
                        fi

                        sleep 5
                    done

                    docker run --rm -i --network "$NETWORK_NAME" --entrypoint sh \\
                        curlimages/curl:8.10.1 < deploy/check-monitoring.sh
                '''
            }
        }
    }

    post {
        success {
            echo "部署成功: https://${SERVER_HOST}"
            echo "后端健康检查: http://${SERVER_HOST}:8081/actuator/health"
            echo "通过 SSH 转发服务器本机端口 9090 和 3000 后访问 Prometheus 和 Grafana"
            echo "Grafana http://127.0.0.1:3000/d/image-exhibition"
        }
        failure {
            echo "部署失败，请查看 Jenkins 控制台日志。"
        }
    }
}
