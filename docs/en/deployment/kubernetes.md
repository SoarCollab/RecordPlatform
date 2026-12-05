# Kubernetes (Helm) Deployment Guide

Deploy RecordPlatform in high-availability Kubernetes clusters using the `deploy/helm/record-platform` Helm chart.

## Prerequisites

- Kubernetes `1.28+`
- Helm `3.14+`
- External Secrets Operator (recommended with HashiCorp Vault for runtime secrets)
- Provisioned infrastructure: MySQL `8.0+`, Redis `7.x`, RabbitMQ `4.x`, Nacos `2.5+`, RustFS / S3-compatible object storage

## Chart Layout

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

## Lint and Template Validation

```bash
helm lint deploy/helm/record-platform
helm lint deploy/helm/record-platform -f deploy/helm/record-platform/values-prod.yaml
helm template record-platform deploy/helm/record-platform \
  -f deploy/helm/record-platform/values-prod.yaml > rendered.yaml
```

## Production Highlights

1. **Distributed BSN Besu Nonce Store**: `values-prod.yaml` enables `fisco.nonceStoreType: redis` so `platform-fisco` coordinates writer ownership per `(chainId, signer)` using Redis atomic Lua leases and monotonic fencing tokens across rolling updates.
2. **External Secrets + Vault**: When `externalSecrets.enabled: true`, the chart renders an `ExternalSecret` pulling `JWT_KEY`, `NACOS_*`, `REDIS_PASSWORD`, `BLOCKCHAIN_RPC_TOKEN`, `FILE_KEY_ENVELOPE_VAULT_*`, and `BSN_BESU_*` from Vault.
3. **Hardened Workloads**: Containers run non-root with `readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, dropped capabilities, minimal `emptyDir` scratch mounts, HTTP/TCP probes, `PodDisruptionBudget`, and `HorizontalPodAutoscaler`.
4. **RabbitMQ 4.x Quorum Queues**: `config.rabbitmqQuorumQueuesEnabled` defaults to `"true"`, removing reliance on removed Classic Mirrored Queues.

## Install or Upgrade

```bash
helm upgrade --install record-platform deploy/helm/record-platform \
  --namespace record-platform --create-namespace \
  -f deploy/helm/record-platform/values-prod.yaml
```
