# Kubernetes (Helm) 部署指南

使用 `deploy/helm/record-platform` Helm Chart 在 Kubernetes 集群部署高可用 RecordPlatform。

## 前置要求

- Kubernetes `1.28+`
- Helm `3.14+`
- External Secrets Operator（推荐配合 HashiCorp Vault 注入运行期凭据）
- 已部署基础设施：MySQL `8.0+`、Redis `7.x`、RabbitMQ `4.x`、Nacos `2.5+`、RustFS / S3 兼容存储

## 目录结构

```text
deploy/helm/record-platform/
├── Chart.yaml
├── values.yaml
├── values-prod.yaml
└── templates/
    ├── _helpers.tpl
    ├── serviceaccount.yaml
    ├── configmap.yaml
    ├── external-secret.yaml
    ├── deployment-backend.yaml
    ├── deployment-storage.yaml
    ├── deployment-fisco.yaml
    ├── deployment-frontend.yaml
    ├── deployment-web-verifier.yaml
    ├── service-*.yaml
    ├── pdb.yaml
    ├── hpa.yaml
    └── ingress.yaml
```

## 快速校验与渲染

```bash
helm lint deploy/helm/record-platform
helm lint deploy/helm/record-platform -f deploy/helm/record-platform/values-prod.yaml
helm template record-platform deploy/helm/record-platform \
  -f deploy/helm/record-platform/values-prod.yaml > rendered.yaml
```

## 生产发布关键配置

1. **BSN Besu 分布式 Nonce Store**：`values-prod.yaml` 默认启用 `fisco.nonceStoreType: redis`，使 `platform-fisco` 在多副本或滚动更新期间通过 Redis 原子 Lua 租约与单调递增 Fencing Token 序列化 `(chainId, signer)` 写入。
2. **External Secrets + Vault**：启用 `externalSecrets.enabled: true` 后，Chart 会生成 `ExternalSecret` 从 `ClusterSecretStore/vault-backend` 同步 `JWT_KEY`、`NACOS_*`、`REDIS_PASSWORD`、`BLOCKCHAIN_RPC_TOKEN`、`FILE_KEY_ENVELOPE_VAULT_*` 与 `BSN_BESU_*`。
3. **只读根文件系统与探针**：所有应用容器默认以非 root 身份运行（`runAsNonRoot: true`、`readOnlyRootFilesystem: true`、`capabilities.drop: [ALL]`），仅挂载必要的 `emptyDir` 临时目录，并配置 `startupProbe`/`livenessProbe`/`readinessProbe`、`PodDisruptionBudget` 与 `HorizontalPodAutoscaler`。
4. **RabbitMQ 4.x Quorum Queues**：`config.rabbitmqQuorumQueuesEnabled` 默认为 `"true"`，无需在集群端配置 Classic Mirrored Queues。

## 部署命令示例

```bash
helm upgrade --install record-platform deploy/helm/record-platform \
  --namespace record-platform --create-namespace \
  -f deploy/helm/record-platform/values-prod.yaml
```
