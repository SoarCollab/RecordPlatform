# Docker Compose 部署

使用 Docker Compose 部署 RecordPlatform。

## 前置条件

- Docker 20.10+
- Docker Compose 2.0+
- 最低 8GB 内存

## 基础设施服务

创建 `docker-compose.infra.yml`：

```yaml
services:
  nacos:
    image: nacos/nacos-server:v2.5.5@sha256:b481c7aaec43c07536b304bb16039d2cd6de8ee45348ce4095be391bc1ccdf4f
    container_name: nacos
    ports:
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${NACOS_PORT:-8848}:8848"
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${NACOS_GRPC_PORT:-9848}:9848"
    environment:
      - MODE=standalone
      - NACOS_AUTH_ENABLE=true
      - NACOS_AUTH_TOKEN=${NACOS_AUTH_TOKEN:?Set NACOS_AUTH_TOKEN in .env}
      - NACOS_AUTH_IDENTITY_KEY=${NACOS_AUTH_IDENTITY_KEY:?Set NACOS_AUTH_IDENTITY_KEY in .env}
      - NACOS_AUTH_IDENTITY_VALUE=${NACOS_AUTH_IDENTITY_VALUE:?Set NACOS_AUTH_IDENTITY_VALUE in .env}
    volumes:
      - nacos_data:/home/nacos/data
    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:8848/nacos/v1/console/health/readiness"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 30s
    restart: unless-stopped

  mysql:
    image: mysql:8.0
    container_name: mysql
    ports:
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${DB_PORT:-3306}:3306"
    environment:
      - MYSQL_ROOT_PASSWORD=${DB_PASSWORD:?Set DB_PASSWORD in .env}
      - MYSQL_DATABASE=RecordPlatform
    volumes:
      - mysql_data:/var/lib/mysql
    command: --character-set-server=utf8mb4 --collation-server=utf8mb4_general_ci
    healthcheck:
      test: ["CMD", "mysqladmin", "ping", "-h", "localhost", "-uroot", "-p${DB_PASSWORD:?Set DB_PASSWORD in .env}"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 15s
    restart: unless-stopped

  redis:
    image: redis:7-alpine
    container_name: redis
    ports:
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${REDIS_PORT:-6379}:6379"
    command: redis-server --requirepass ${REDIS_PASSWORD:?Set REDIS_PASSWORD in .env}
    volumes:
      - redis_data:/data
    healthcheck:
      test: ["CMD", "redis-cli", "-a", "${REDIS_PASSWORD:?Set REDIS_PASSWORD in .env}", "ping"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 5s
    restart: unless-stopped

  rabbitmq:
    image: rabbitmq:4.3.8-management@sha256:188a8aa3939d71770319697fc2cdd47f1e5e8f1ad450c7cab802c498ccd01afc
    container_name: rabbitmq
    ports:
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${RABBITMQ_PORT:-5672}:5672"
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${RABBITMQ_MANAGEMENT_PORT:-15672}:15672"
    environment:
      - RABBITMQ_DEFAULT_USER=${RABBITMQ_USERNAME:?Set RABBITMQ_USERNAME in .env}
      - RABBITMQ_DEFAULT_PASS=${RABBITMQ_PASSWORD:?Set RABBITMQ_PASSWORD in .env}
    volumes:
      - rabbitmq_data:/var/lib/rabbitmq
    healthcheck:
      test: ["CMD", "rabbitmq-diagnostics", "-q", "ping"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 30s
    restart: unless-stopped

  minio-a:
    image: rustfs/rustfs:1.0.7@sha256:69bd3c4d8d79b74723bfd68c9fbd9085155d4d4b44a5a136d87502f3075cc68c
    container_name: minio-a
    ports:
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${MINIO_A_API_PORT:-9000}:9000"
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${MINIO_A_CONSOLE_PORT:-9001}:9001"
    environment:
      - RUSTFS_ACCESS_KEY=${S3_ACCESS_KEY:?Set S3_ACCESS_KEY in .env}
      - RUSTFS_SECRET_KEY=${S3_SECRET_KEY:?Set S3_SECRET_KEY in .env}
      - RUSTFS_CORS_ALLOWED_ORIGINS=${CORS_ALLOWED_ORIGINS:?Set CORS_ALLOWED_ORIGINS in .env}
      - RUSTFS_CONSOLE_ENABLE=true
      - RUSTFS_VOLUMES=/data
    volumes:
      - minio_a_data:/data
    healthcheck:
      test: ["CMD-SHELL", "wget -q --spider http://localhost:9000/health || exit 1"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 10s
    restart: unless-stopped

  minio-b:
    image: rustfs/rustfs:1.0.7@sha256:69bd3c4d8d79b74723bfd68c9fbd9085155d4d4b44a5a136d87502f3075cc68c
    container_name: minio-b
    ports:
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${MINIO_B_API_PORT:-9010}:9000"
      - "${INFRA_BIND_ADDRESS:-127.0.0.1}:${MINIO_B_CONSOLE_PORT:-9011}:9001"
    environment:
      - RUSTFS_ACCESS_KEY=${S3_ACCESS_KEY:?Set S3_ACCESS_KEY in .env}
      - RUSTFS_SECRET_KEY=${S3_SECRET_KEY:?Set S3_SECRET_KEY in .env}
      - RUSTFS_CORS_ALLOWED_ORIGINS=${CORS_ALLOWED_ORIGINS:?Set CORS_ALLOWED_ORIGINS in .env}
      - RUSTFS_CONSOLE_ENABLE=true
      - RUSTFS_VOLUMES=/data
    volumes:
      - minio_b_data:/data
    healthcheck:
      test: ["CMD-SHELL", "wget -q --spider http://localhost:9000/health || exit 1"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 10s
    restart: unless-stopped

  # ── Observability (OpenTelemetry) ──────────────────────────────────────────

  jaeger:
    image: jaegertracing/jaeger:2.23.0@sha256:3823829974ccfc2485d2e48b165579091f32295022ae80ca49704e2f4834116e
    container_name: jaeger
    ports:
      - "${OBSERVABILITY_BIND_ADDRESS:-127.0.0.1}:${JAEGER_UI_PORT:-16686}:16686"   # Jaeger UI
    expose:
      - "4317"          # OTLP gRPC (internal, used by otel-collector)
      - "4318"          # OTLP HTTP
      - "13133"         # OTel healthcheckv2 extension
    healthcheck:
      test: ["CMD-SHELL", "wget -q --spider http://localhost:13133/status || exit 1"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 10s
    restart: unless-stopped

  otel-collector:
    image: otel/opentelemetry-collector-contrib:0.123.0
    container_name: otel-collector
    ports:
      - "${OBSERVABILITY_BIND_ADDRESS:-127.0.0.1}:${OTEL_GRPC_PORT:-4317}:4317"     # OTLP gRPC
      - "${OBSERVABILITY_BIND_ADDRESS:-127.0.0.1}:${OTEL_HTTP_PORT:-4318}:4318"     # OTLP HTTP
      - "${OBSERVABILITY_BIND_ADDRESS:-127.0.0.1}:${OTEL_PROMETHEUS_PORT:-8889}:8889"     # Prometheus metrics
    volumes:
      - ./config/otel-collector-config.yaml:/etc/otelcol-contrib/config.yaml:ro
    depends_on:
      jaeger:
        condition: service_healthy
    restart: unless-stopped

volumes:
  nacos_data:
  mysql_data:
  redis_data:
  rabbitmq_data:
  minio_a_data:
  minio_b_data:
```

## 应用服务

创建 `docker-compose.app.yml`：

::: warning 重要：DUBBO_HOST 配置
在 Docker 环境中，Dubbo 提供者服务（storage、fisco）必须使用宿主机可访问的 IP 进行注册，而非 Docker 内部桥接网络 IP。如果未正确配置 `DUBBO_HOST`，后端服务将无法发现和调用提供者服务，导致 "No provider available" 错误。
:::

```yaml
services:
  storage:
    build:
      context: .
      dockerfile: platform-storage/Dockerfile
    container_name: platform-storage
    ports:
      - "8092:8092"
    environment:
      - SPRING_PROFILES_ACTIVE=prod
      - NACOS_HOST=nacos
      - DUBBO_HOST=${DUBBO_HOST:-host.docker.internal}  # Docker 环境必须配置
    depends_on:
      - nacos
      - redis
    restart: unless-stopped

  fisco:
    build:
      context: .
      dockerfile: platform-fisco/Dockerfile
    container_name: platform-fisco
    ports:
      - "8091:8091"
    environment:
      - SPRING_PROFILES_ACTIVE=prod
      - NACOS_HOST=nacos
      - NACOS_PORT=${NACOS_PORT:-8848}
      - NACOS_USERNAME=${NACOS_USERNAME:?Set NACOS_USERNAME in .env}
      - NACOS_PASSWORD=${NACOS_PASSWORD:?Set NACOS_PASSWORD in .env}
      - DUBBO_HOST=${DUBBO_HOST:-host.docker.internal}  # Docker 环境必须配置
      - BLOCKCHAIN_RPC_TOKEN=${BLOCKCHAIN_RPC_TOKEN:?Set BLOCKCHAIN_RPC_TOKEN in .env}
      - BLOCKCHAIN_ACTIVE=${BLOCKCHAIN_ACTIVE:-local-fisco}
      - BSN_BESU_RPC_URL=${BSN_BESU_RPC_URL:-}
      - BSN_BESU_CHAIN_ID=${BSN_BESU_CHAIN_ID:-}
      - BSN_BESU_PRIVATE_KEY=${BSN_BESU_PRIVATE_KEY:-}  # 生产环境应使用部署密钥
      - BSN_BESU_CONTRACT_STORAGE=${BSN_BESU_CONTRACT_STORAGE:-}
      - BSN_BESU_CONTRACT_SHARING=${BSN_BESU_CONTRACT_SHARING:-}
      - BSN_BESU_NONCE_STATE_DIRECTORY=/var/lib/record-platform/besu-nonce
      # 所选活动链必须提供完整的部署回执证据。
      - FISCO_SHARING_DEPLOYMENT_TX=${FISCO_SHARING_DEPLOYMENT_TX:?Set FISCO_SHARING_DEPLOYMENT_TX in .env}
      - FISCO_SHARING_DEPLOYMENT_BLOCK=${FISCO_SHARING_DEPLOYMENT_BLOCK:?Set FISCO_SHARING_DEPLOYMENT_BLOCK in .env}
      - FISCO_SHARING_DEPLOYMENT_EFFECTIVE_AT=${FISCO_SHARING_DEPLOYMENT_EFFECTIVE_AT:?Set FISCO_SHARING_DEPLOYMENT_EFFECTIVE_AT in .env}
      - FISCO_STORAGE_DEPLOYMENT_TX=${FISCO_STORAGE_DEPLOYMENT_TX:?Set FISCO_STORAGE_DEPLOYMENT_TX in .env}
      - FISCO_STORAGE_DEPLOYMENT_BLOCK=${FISCO_STORAGE_DEPLOYMENT_BLOCK:?Set FISCO_STORAGE_DEPLOYMENT_BLOCK in .env}
      - FISCO_STORAGE_DEPLOYMENT_EFFECTIVE_AT=${FISCO_STORAGE_DEPLOYMENT_EFFECTIVE_AT:?Set FISCO_STORAGE_DEPLOYMENT_EFFECTIVE_AT in .env}
    volumes:
      - ./platform-fisco/src/main/resources/conf:/app/conf
      # BLOCKCHAIN_ACTIVE=bsn-besu 时必需；镜像已为 app 用户预建该目录。
      - besu_nonce_data:/var/lib/record-platform/besu-nonce
    depends_on:
      - nacos
    restart: unless-stopped

  backend:
    build:
      context: .
      dockerfile: platform-backend/Dockerfile
    container_name: platform-backend
    ports:
      - "8000:8000"
    environment:
      - SPRING_PROFILES_ACTIVE=prod
      - NACOS_HOST=nacos
      # 后端是 Dubbo 消费者，不需要 DUBBO_HOST
    depends_on:
      - storage
      - fisco
      - mysql
      - redis
      - rabbitmq
    restart: unless-stopped

  frontend:
    build:
      context: ./platform-frontend
      dockerfile: Dockerfile
    container_name: platform-frontend
    ports:
      - "80:80"
    environment:
      - PUBLIC_API_BASE_URL=http://backend:8000/record-platform
    depends_on:
      - backend
    restart: unless-stopped

volumes:
  # 本地具名卷：在当前 Docker 主机上替换容器后仍保留。
  besu_nonce_data:
```

## 部署步骤

### 1. 配置环境变量

```bash
cp .env.example .env
vim .env
```

### 2. 启动基础设施

```bash
docker-compose -f docker-compose.infra.yml up -d
```

### 3. 等待服务就绪

```bash
# 检查 Nacos
curl http://localhost:8848/nacos

# 检查 MySQL
docker-compose -f docker-compose.infra.yml exec mysql mysql -uroot -p -e "SELECT 1"
```

### 4. 构建并启动应用

```bash
# 构建镜像
docker-compose -f docker-compose.app.yml build

# 启动服务
docker-compose -f docker-compose.app.yml up -d
```

### 5. 验证部署

```bash
# 查看日志
docker-compose -f docker-compose.app.yml logs -f

# 健康检查
curl http://localhost:8000/record-platform/actuator/health
```

## 扩容

高可用场景下，扩展 backend 实例：

```bash
docker-compose -f docker-compose.app.yml up -d --scale backend=3
```

在 backend 实例前使用负载均衡器（nginx, traefik）。

当 `BLOCKCHAIN_ACTIVE=bsn-besu` 的实例共享同一 signer 且使用默认 `BSN_BESU_NONCE_STORE_TYPE=file` 时，禁止扩容 `fisco` 服务。固定容器名只是额外的 Compose 防误操作措施；权威 JVM 启动门禁是 `BSN_BESU_NONCE_STATE_DIRECTORY` 中按 `(chainId, signer)` 持有的独占文件锁。示例使用镜像预建权限的具名卷，使非 root `app` 用户能够写入；该卷必须持久化，并且在同一 Docker 主机上只能挂给已完成 fencing 的替代实例。若需要在多机或 Kubernetes 中支持滚动更新与自动故障切换，请启用分布式 `BSN_BESU_NONCE_STORE_TYPE=redis`（基于 Redis Lua 租约与单调 Fencing Token）。

## DUBBO_HOST 配置说明

`DUBBO_HOST` 环境变量对于 Docker 部署至关重要。它指定 Dubbo 提供者向 Nacos 注册时使用的 IP 地址。

### 不同场景的配置值

| 场景 | DUBBO_HOST 值 | 说明 |
|------|---------------|------|
| Docker Desktop（Mac/Windows）| `host.docker.internal` | 解析到宿主机的特殊 DNS 名称 |
| Linux 上的 Docker | 宿主机 IP（如 `192.168.1.100`）| 使用实际网络 IP |
| Docker Compose（同一网络）| 容器名（如 `platform-storage`）| 使用内部 Docker DNS |
| Kubernetes | Pod IP 或 Service IP | 使用 K8s 服务发现 |

### 故障排查

**症状**：后端启动正常但无法调用 storage/fisco 服务

**检查服务注册**：
```bash
# 查看 Nacos 中注册的服务
curl "http://localhost:8848/nacos/v1/ns/instance/list?serviceName=platform-storage"
```

如果注册的 IP 显示为 `172.x.x.x`（Docker 内部 IP），说明 `DUBBO_HOST` 配置不正确。

**解决方法**：在 `.env` 文件中添加 `DUBBO_HOST`：
```bash
# .env
DUBBO_HOST=host.docker.internal  # Docker Desktop 用户
# 或
DUBBO_HOST=192.168.1.100         # Linux 用户，使用实际宿主机 IP
```
