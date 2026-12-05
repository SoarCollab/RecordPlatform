# Deployment

Deployment and operations guide for RecordPlatform.

## Contents

- [Environment Setup](environment-setup) - Complete environment setup from scratch
- [Docker Compose](docker-compose) - Container-based deployment
- [Kubernetes (Helm)](kubernetes) - Production Helm chart and Vault ESO orchestration
- [Production](production.md) - Production environment setup
- [Monitoring](monitoring) - Metrics, alerts, and health checks
- [Container releases](container-release) - Public GHCR packages and anonymous pull verification
- [Platform administrator bootstrap](platform-administrator-bootstrap) - One-time local password-file provisioning and recovery boundary

## Deployment Options

| Option | Use Case | Complexity |
|--------|----------|------------|
| Manual JAR | Development, testing | Low |
| Docker Compose | Single-host production | Medium |
| Kubernetes | Multi-node production | High |

## Quick Reference

### Service Ports

| Service | Port | Protocol |
|---------|------|----------|
| platform-backend | 8000 | HTTP/REST |
| platform-fisco | 8091 | Dubbo Triple |
| platform-storage | 8092 | Dubbo Triple |
| platform-frontend | 5173 (dev) / 8080 (container, map host 80 if needed) | HTTP |

### Startup Order

```
1. Infrastructure (Nacos, MySQL, Redis, RabbitMQ, S3, FISCO)
2. platform-storage (Dubbo Provider)
3. platform-fisco (Dubbo Provider)
4. platform-backend (Dubbo Consumer)
5. platform-frontend (optional, can deploy separately)
```

### Profiles

| Profile | Use Case | Features |
|---------|----------|----------|
| `local` | Local development | Debug logging, Swagger enabled |
| `dev` | Development server | Partial logging |
| `prod` | Production | Swagger disabled, SSL required |
