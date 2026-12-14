# RecordPlatform 代码与架构演进指南

> 基线提交：`main@2195033d`（评估日期：2026-12-04）  
> 定位：面向维护者与核心贡献者的源码体检、2026 主流技术栈对标与可落地演进蓝图

## 1. 文档定位与架构现状基线

### 1.1 与规范路线图的分工边界

本指南与仓库唯一的规范交付路线图 `ROADMAP.md` 形成互补分工：

- **`ROADMAP.md` 与 [P0/P1/P2/P3 交付证据矩阵](delivery-evidence)**：负责锁定已完成阶段的交付合同、exact-main CI 证据、环境指纹与发布门禁。
- **本演进指南**：基于对业务源码、构建配置、容器编排、前端工程与 CI 工作流的实证审计，聚焦**内部代码结构健康度、2026 主流生态演进对标、具体重构蓝图与分波次（Wave E1–E5）演进计划**。

### 1.2 已建立的高壁垒工程基线

在讨论改进空间前，需客观确认项目经过 P0–P3 演进后已经具备的核心工程资产：

| 维度 | 当前实测基线 | 已落地的工程壁垒 |
| --- | --- | --- |
| 运行时与后端框架 | Java 21、Spring Boot `4.1.2`、Apache Dubbo `3.3.7`（Triple）、MyBatis Plus `3.5.18`、Resilience4j `2.4.0`、Redisson `4.8.0` | 已完成 Spring Boot 4 迁移并启用虚拟线程；具备完整 Saga + Outbox 异步闭环与 42 个顺序 Flyway 迁移（`V1.0.0`~`V1.23.0`） |
| 密钥治理与密码敏捷 | Envelope Encryption、Vault Transit KMS、自动轮换、Crypto Agility 注册表、`grant-v1` 交付 | 支持 `FOR UPDATE SKIP LOCKED` 信封轮换、闭集 Suite 注册表防降级，以及 60 秒单次/同会话重试的 `grant-v1` 无明文 DEK 交付 |
| 存证与公开验证 | Ed25519 Signed Proof ZIP v2、`platform-verifier`（SDK / CLI / Web）、合约身份注册表 | 独立验证面不依赖主库直连，校验链身份、runtime bytecode、部署回执与 Merkle 批次根 |
| 大文件传输 | S3 原生 Direct Multipart Upload + 浏览器有界流式下载 | 主路径脱离后端中转，客户端使用 File System Access + Framed AEAD v2，64 MiB 内存硬上限与 96 MiB 受限堆 CI 门禁验证 |
| 平台控制平面 | 独立 `/platform` 控制面与管理员邀请流程 | 写操作强制 UUID `Idempotency-Key` + `expectedVersion` 乐观锁，实现强幂等与审计原子持久化 |
| 前端技术栈 | Svelte `5.57.3`、SvelteKit `3.1.1`（静态打包）、Vite `8.3.7`、TypeScript `6.0.3`、Tailwind CSS `4.3.5` | 采用 Svelte 5 Runes 响应式模型，OpenAPI 自动生成 `generated.ts` 并纳入 CI 阻断门禁 |
| 自动化验证门禁 | GitHub Actions 9 个工作流 + `check_consistency.py` | 覆盖 MinIO/Redis/Toxiproxy 真实故障矩阵、OTel Agent SHA-256 校验、文档一致性与覆盖率门禁 |

### 1.3 仓库规模实测快照

基于当前工作区主源码与测试代码的统计结果如下：

| 模块 | 主源码规模 | 测试代码规模 | 核心职责 |
| --- | --- | --- | --- |
| `platform-backend` | 80,670 行 Java 代码（覆盖 `backend-api`/`common`/`dao`/`service`/`web`） | 269 个测试文件（`web` 127、`service` 123、`common` 17、`api` 1、`dao` 1） | REST 控制面、业务编排、CQRS 查询、Saga/Outbox、多租户与密钥生命周期 |
| `platform-storage` | 28 个主类 | 29 个测试类（含 Testcontainers/Toxiproxy IT） | 故障域感知 S3 客户端管理、直传晋升、降级写入追踪、一致性修复与再平衡 |
| `platform-fisco` | 62 个主类、2 份核心合约（`Storage.sol` 260 行、`Sharing.sol` 314 行） | 17 个测试类 | 多链适配器（Local FISCO / BSN FISCO / BSN Besu）、合约指纹治理与 Nonce 状态存储 |
| `platform-verifier` | 47 个主类（`sdk`、`cli-verifier`、`web-verifier`） | 16 个测试类 | Signed Proof ZIP v2 解析、签名校验、在线状态与链根核验 |
| `platform-api` | 35 个主类 | 3 个测试类 | 跨服务 Dubbo 接口契约（`BlockChainService`、`DistributedStorageService`）与请求/响应模型 |
| `platform-frontend/src` | 36,922 行非测试、非生成 `.svelte`/`.ts` 源码 | Vitest 单元测试 + 1 个 Playwright 内存 E2E 专项 | 用户工作台、管理端、平台控制面、浏览器端流式加解密 |

---

## 2. 源码深度诊断：7 大结构性瓶颈与实证隐患

通过对全仓源码与运行配置的逐项核查，当前系统存在以下 7 类结构性瓶颈与确定性隐患，按风险等级由高到低归类如下：

| 编号 | 问题域 | 风险等级 | 核心表现（基于源码实证） |
| --- | --- | --- | --- |
| D-1 | 多实例并发与锁边界 | **P0** | Outbox 查询与提交事务分离；SSE 与 L1 缓存仅单机有效；存储调度与 Besu 文件锁限制水平扩展 |
| D-2 | 基础设施 EOL 与供应链风险 | **P0** | MinIO（社区版归档 + `bitnamilegacy` 冻结）、Jaeger v1（EOL）、RabbitMQ 3.x（停止社区支持）与 SkyWalking 残留 |
| D-3 | 巨型上帝类与兼容债务 | **P1** | 单文件超 2,000~4,800 行的上帝类集中；`legacy/compat/fallback` 分布广泛且缺乏 ArchUnit 边界守卫 |
| D-4 | 认证会话与合约权限治理 | **P1** | 前端 `localStorage` 存储 JWT；单一对称 HMAC512 刷新；`Storage.sol` 核心写函数缺少 `onlyOperator` 与单源构建 |
| D-5 | 多模块 POM 版本撕裂与云原生缺口 | **P1** | 根 `pom.xml` 无统一 BOM 导致跨模块依赖版本分歧；缺少 Helm/Kustomize 编排产物与文档版本同步 |
| D-6 | 运行时滞后与存证生态互操作 | **P2** | 锁定 JDK 21 错失 JDK 25 LTS（`ScopedValue` / 消除虚拟线程 Pinning / 原生 PQC）；缺乏标准外部互操作协议 |
| D-7 | 检索扩展性、前端线程与 AI 接口 | **P2** | `LIKE` 模糊检索全表扫描；前端加密/哈希占用主线程；缺少只读 MCP Server 与核心业务全链路 E2E |

### 2.1 D-1：多实例水平扩展下的 5 处并发与一致性隐患（P0）

[生产环境部署指南](/zh/deployment/production) 推荐部署 2~3+ 个 `backend` 与 `storage` 实例，但当前源码中存在 5 处阻碍真无状态水平扩展的并发短板：

1. **Outbox `FOR UPDATE SKIP LOCKED` 锁边界失效**
   - **实证位置**：`OutboxEventMapper.fetchPendingEvents()`（`OutboxEventMapper.java:21-24`）正确使用了 `FOR UPDATE SKIP LOCKED` 过滤 `PENDING` 事件；但调用链 `OutboxPublisher.publishPendingEvents()`（`@Scheduled(fixedDelay = 2000)`）和 `publishPendingEventsForTenant()` 既未开启 `@Transactional`，也未加 `@DistributedLock`。
   - **隐患根因**：在默认 `autocommit=1` 下，`fetchPendingEvents()` 执行完毕后立即提交并释放数据库行锁，随后才逐条进入 `self.publishSingleEvent()`（`REQUIRES_NEW`）。当多实例并发触发调度时，实例 B 会拉取到实例 A 正在发送但尚未 `markSent` 的同一批事件，导致 RabbitMQ 重复投递，放大下游幂等压力。
2. **SSE 连接与在线状态纯单机内存存储**
   - **实证位置**：`SseEmitterManager`（`SseEmitterManager.java:48-49`）使用 JVM 进程内 `ConcurrentHashMap`（`emittersByTenant`、`onlineUsersByTenant`）管理连接。
   - **隐患根因**：缺乏跨实例消息扇出机制（如 Redis Pub/Sub 或 Streams）。在多实例负载均衡拓扑下，用户连接在节点 A，而节点 B 触发的好友分享、存证完成或系统公告事件无法推送到节点 A，同时各节点统计的在线人数互相割裂。
3. **CQRS L1 本地缓存无跨节点失效广播**
   - **实证位置**：`CacheConfiguration`（`CacheConfiguration.java:48-61`）配置了基于本地内存的 `CaffeineCacheManager`（`fileDecryptInfo`、`fileAddress`、`fileMeta`、`fileList`、`transaction`，TTL 30 分钟、最大 10,000 条目）。
   - **隐患根因**：写路径仅触发本节点 Spring Cache `evict`，未向集群广播失效消息。文件元数据变更、权限撤销或状态切换后，其余实例最多存在 30 分钟的陈旧读窗口。
4. **`platform-storage` 多实例调度与拓扑视图竞争**
   - **实证位置**：`StandbyPoolManager.checkDomainHealthAndPromote()`（`StandbyPoolManager.java:43`）每 30 秒检查并提升备用节点，无分布式锁；`DomainRecoveryListener.checkPendingSyncs()`（`DomainRecoveryListener.java:127`）仅使用本机 `AtomicBoolean syncInProgress` 防重入；`S3Monitor` 与 `FaultDomainManager` 维护进程内节点健康状态与一致性哈希环。
   - **隐患根因**：虽有 `ConsistencyRepairService` 与 `RebalanceService` 使用了 Redisson `RLock`，但备用域自动提升与降级恢复兜底扫描在多实例并跑时会产生状态视图漂移与重复操作竞争。
5. **`platform-fisco` BSN Besu 本地文件锁 Nonce 限制**
   - **实证位置**：`BsnBesuFileNonceStateStore` 基于本地文件系统锁维护交易 Nonce。
   - **隐患根因**：同一 `(chainId, signer)` 不允许双活实例或新旧 Pod 重叠滚动更新，迫使生产环境只能采用单 Active + 外部 Fencing 冷备，无法直接契合 Kubernetes 标准无状态滚动发布模型。

### 2.2 D-2：基础设施 EOL、供应链风险与遥测残留（P0）

结合 `docker-compose.infra.yml`、各模块 `pom.xml` 与部署文档，基础设施存在显著的版本生命周期与技术债问题：

- **MinIO 双重终止维护风险**：`docker-compose.infra.yml` 仍固定在 `bitnamilegacy/minio:2024.11.7-debian-12-r2`。Bitnami 已于 2025 年 8 月将历史版本化镜像迁入不再更新安全补丁的 `bitnamilegacy` 仓库；更关键的是，MinIO Community Edition 已于 2025 年末进入维护模式并于 2026 年初正式归档停止维护。此外，`platform-storage` 的 AWS SDK v2 因 `2.57+` 在 MinIO/Toxiproxy 故障矩阵中出现 499 断流回归而被强制锁回 `2.44.4`（见 `platform-storage/pom.xml` 注释），与 `platform-backend` 使用的 `2.57.12` 形成分裂。
- **Jaeger v1 EOL 与 SkyWalking 双轨残留**：`docker-compose.infra.yml` 使用 `jaegertracing/all-in-one:1.68.0`（Jaeger v1 已于 2025-12-31 到达官方生命周期终点，架构已全面演进为基于 OTel Collector 的 Jaeger v2）。与此同时，仓库虽已在 Dockerfile 集成并校验 `opentelemetry-javaagent.jar v2.28.0`，但 `platform-storage/pom.xml`、`platform-fisco/pom.xml`、`logback-spring.xml` 与 `production.md` 中仍残留 `skywalking-toolkit 9.6.0` 与 `--skywalking` 启动参数。
- **RabbitMQ 3.x 社区支持结束与文档过时**：`docker-compose.infra.yml` 使用 `rabbitmq:3-management`（RabbitMQ 3.13 社区支持已于 2024-09 结束），而 `production.md` 仍建议使用 3 节点“镜像队列”——RabbitMQ 4.x 已彻底移除 Classic Mirrored Queues，全面强制 Quorum Queues 与 Khepri 元数据存储。Nacos 镜像（`v2.3.0`）亦明显滞后。
- **P6 安全门禁尚未收口**：`security-poc.yml`（Semgrep、全量 Trivy、CycloneDX SBOM）与 `contract-security.yml`（Slither）仍为信息观察级，尚未按统一例外/到期模型分阶段转为发布阻断；发布流水线 `release.yml` 已生成 SBOM 和镜像，但缺少 Cosign 镜像签名与 SLSA Provenance 溯源证明。

### 2.3 D-3：巨型上帝类与多代兼容路径债务（P1）

全仓注释和编码纪律良好（`TODO/FIXME` 全仓仅各 1~2 处），但高速迭代中功能持续叠加到既有门面类中，形成了严重的职责膨胀，并伴随大量历史兼容代码滞留：

| 模块 | 代表性巨型文件（实测行数） | 职责过载与兼容债务特征 |
| --- | --- | --- |
| `backend-service` | `FileUploadServiceImpl.java`（4,826 行 / 167 方法）<br/>`FileServiceImpl.java`（2,747 行 / 101 方法）<br/>`FileUploadRedisStateManager.java`（1,741 行）<br/>`SignedProofArchiveServiceImpl.java`（1,652 行）<br/>`FileKeyEnvelopeService.java`（1,440 行） | 上传门面同时承载直传会话、分片校验、过期清理、人工对账恢复、传统代理上传与加密状态初始化；`FileServiceImpl` 混杂文件 CRUD、链上存证、公开/私密/好友分享与版本链。全模块检出 `legacy/compat/fallback` 匹配 **674 处** |
| `platform-storage` | `DistributedStorageServiceImpl.java`（2,217 行）<br/>`DirectUploadPromotionService.java`（2,159 行）<br/>`DegradedWriteTracker.java`（1,564 行）<br/>`ConsistencyRepairService.java`（1,114 行） | Dubbo RPC 入口、同端/跨端晋升流、对象读路由、集群监控聚合与传统块存储逻辑耦合；检出 `legacy/compat/fallback` **155 处** |
| `platform-verifier` | `DefaultProofVerifier.java`（1,076 行） | ZIP 边界校验、JSON 规范化、签名、Merkle 与链根核验集中于单类 |
| `platform-frontend` | `download.svelte.ts`（1,587 行）<br/>`boundedDownloader.ts`（1,339 行）<br/>`admin/files/+page.svelte`（1,252 行）<br/>`upload.svelte.ts`（1,088 行）<br/>`files/+page.svelte`（1,071 行） | 下载队列状态、IndexedDB/Storage 适配、重连/刷新栅栏、流式分片解码耦合；管理端与文件列表页面组件内联大量弹窗、筛选与批量操作逻辑；检出 `legacy/compat/fallback` **260 处** |

同时，后端（`backend-service` / `backend-web`）与存储模块均未引入 **ArchUnit** 或 **Spring Modulith** 结构测试。尽管包结构上已有子域划分（如 `service/key`、`service/manifest`、`service/attestation`、`service/proof`），但仍缺少自动化机制阻止跨领域循环依赖或旁路调用 DAO。

### 2.4 D-4：认证会话模型与智能合约权限治理缺口（P1）

1. **前端 Token 存储与会话刷新安全面**：
   - `platform-frontend/src/lib/utils/authSession.ts` 将 JWT Token 与过期时间直接保存在 `localStorage`（勾选记住我）或 `sessionStorage` 中，在遭遇 XSS 攻击时存在凭证直接被窃取的风险。
   - `JwtUtils`（`JwtUtils.java:72`）使用单一对称 `HMAC512` 密钥签发与验签，且 `AuthorizeController.refreshAccessToken()` 基于尚未过期的旧 Access Token 换取新 Token，尚未演进为“短生命周期 Access Token + `HttpOnly; SameSite` Refresh Token 轮换（Rotation）与重用检测吊销”，也缺乏非对称签名（EdDSA/RS256）JWKS 对外验签、Passkey（WebAuthn）无密码认证及企业级 OIDC/SAML 单点登录能力。
2. **智能合约权限边界与双源漂移风险**：
   - `platform-fisco/contract/Sharing.sol` 定义了 `operator` 角色与 `onlyOperator` 修饰器并保护了分享与 `storeAttestationBatch` 函数；然而其继承的父合约 `Storage.sol` 中的核心写入/删除入口 `storeFile`、`deleteFile`、`deleteFiles` **均未受 `onlyOperator` 约束**（`requireFileOwner` 仅比对传入的字符串参数 `uploader`）。虽然生产链上由平台私钥代发，但合约层自身缺少对非授权调用者的访问控制边界。
   - 合约源码同时存在于 `platform-fisco/contract/`（各 260/314 行）与 `platform-fisco/src/main/contracts/`（完全同行数副本），存在双源同步漂移隐患；且链上数据读取直接耦合合约数组/映射查询，缺乏独立链下事件索引器。

### 2.5 D-5：多模块 BOM 缺失、云原生缺口与文档版本漂移（P1）

- **根 `pom.xml` 缺乏统一 `dependencyManagement`**：根目录 `pom.xml` 仅声明 `<modules>`，导致 5 个子项目各自维护依赖与插件版本，已产生明显版本撕裂：
  - `netty`：`4.2.20.Final`（backend） vs `4.2.17.Final`（api/storage/fisco）
  - `log4j2`：`2.26.1`（api/backend） vs `2.25.5`（storage/fisco/verifier）
  - `commons-lang3`：`3.21.0`（backend） vs `3.20.0`（storage/fisco/verifier）
  - `protobuf`：`4.36.2`（api/backend/storage） vs `4.34.1`（fisco）
  - `aws-sdk`：`2.57.12`（backend） vs `2.44.4`（storage）
  - `jacoco`：`0.8.16`（backend） vs `0.8.14`（verifier）；`maven-failsafe-plugin`：`3.6.1` vs `3.5.5`
- **云原生标准编排缺失**：全仓只有 `docker-compose.infra.yml`、5 个独立 `Dockerfile` 和面向宿主机进程的 `scripts/start.sh`，缺少生产级的 **Kubernetes Manifests / Helm Chart / Kustomize**、探针与优雅停机基线及 Secret 动态挂载方案（External Secrets Operator 对接 Vault）。
- **文档基线漂移**：`AGENTS.md`（写 Spring Boot `3.5.11`）和 `GEMINI.md`（写 Spring Boot `3.2.11`）仍停留在 Spring Boot 3.x 描述，而源码实际已迁移至 `4.1.2`；`ROADMAP.md` P6 仍引用旧 `commons-lang3 3.17.0` 告警快照（实际已升级至 `3.20.0`/`3.21.0`）。

### 2.6 D-6：JDK 21 锁定与存证互操作标准空白（P2）

- **运行时错失 JDK 25 LTS 关键红利**：各 POM 通过 Maven Enforcer 插件将 Java 锁在 `[21,22)`。虽然平台已使用虚拟线程，但在 JDK 21 下仍受 `synchronized` 载体线程 Pinning 制约；同时 `TenantContext` 依赖 `ThreadLocal`（需在 `AsyncConfiguration` 显式包装透传），尚未受益于 JDK 25 LTS 的 **JEP 491**（虚拟线程无 Pinning 同步）、**JEP 506**（`ScopedValue` 不可变安全上下文传递）、**Project Leyden AOT 类加载缓存**（JEP 483/514/515）以及原生 **JEP 496 (ML-KEM) / JEP 497 (ML-DSA)** 后量子标准密码提供者（可直接兑现 P3-3 预留但标为未实现的后量子套件条目）。
- **存证格式与行业互操作**：Signed Proof ZIP v2 在自验证场景设计严谨，但属于项目自定义协议，尚未对接 **RFC 3161 TSA 可信时间戳**、**W3C Verifiable Credentials 2.0 / DID** 以及 **C2PA Content Credentials** 等通用行业标准。

### 2.7 D-7：全文检索瓶颈、前端计算阻塞与 AI-Native 接口空白（P2）

- **数据库检索退化**：`FileQueryServiceImpl.applyKeywordFilter()`（`FileQueryServiceImpl.java:727-729`）直接拼装 MyBatis Plus `.like(File::getFileName, ...).or().like(File::getFileHash, ...)`，产生 `LIKE '%keyword%'` 前导通配符查询，在海量文件场景下绕过 B-Tree 索引引发全表扫描。
- **前端主线程加解密阻塞与状态管理缺失**：`crypto.ts`、`framedAead.ts`、`boundedDownloader.ts` 在浏览器主线程执行 WebCrypto 加解密与分片哈希校验，大文件并发时容易影响 UI 帧率；前端直接手写请求与状态轮询，未引入 `@tanstack/svelte-query` 等服务端状态缓存层，缺乏编译期 i18n（如 Paraglide JS）与除下载内存外的端到端业务回归（登录/直传/分享/平台控制面）。
- **AI-Native 与数据合规能力缺口**：项目已使用 Dubbo `3.3.7` Triple 协议，但尚未借助 Nacos 3.x MCP Registry 或独立只读适配器将**公开验证、存证批次溯源、租户审计摘要**以受控 **MCP (Model Context Protocol)** 工具形式开放；同时缺少上传前/异步敏感信息扫描（DLP）扩展点。

---

## 3. 2026 主流架构方案对标与选型决策矩阵

结合个人/团队可维护开源项目的资源边界，演进选型坚持**“高收益、低运维熵、不盲目拆服务”**原则：

| 架构维度 | 当前方案 | 2026 主流成熟方案 | 推荐选型与演进权衡 |
| --- | --- | --- | --- |
| **服务拆分粒度** | `backend` 模块化单体 + `storage`/`fisco` 两个独立 Dubbo Provider | **Spring Modulith 2.0 + ArchUnit**（强化模块化边界） vs 微服务细粒度拆分 | **保持现有 3 核心服务拓扑，深化模块化单体**：绝不将 `backend-service` 强拆成十几个微服务，避免把本地事务硬变成复杂分布式事务；用 ArchUnit + Spring Modulith 守卫域边界 |
| **Outbox 与异步事件** | 自研 `outbox_event` 轮询表 + RabbitMQ 3.x | **Spring Modulith 2.0 Event Publication Registry** / **Debezium CDC** | **短期修锁边界，中期复用或评估 Modulith Registry**：先修复 `OutboxPublisher` 事务/Lease 锁保证多实例严格一次拉取；仅当异步吞吐达到数据库轮询上限时再考虑 Debezium CDC |
| **多实例实时推送与缓存** | 单机 `ConcurrentHashMap` SSE + 单机 30m Caffeine L1 | **Redis Pub/Sub 或 Streams 扇出** + **L1 失效广播** / Valkey | **低成本 Redis 扇出改造**：保持架构轻量，不引入 Kafka/独立推送网关，利用已有 Redis 增加轻量跨节点事件扇出与 L1 缓存精准驱逐频道 |
| **对象存储底座与 `platform-storage`** | 应用层 6,000+ 行 S3 故障域/仲裁/修复 + `bitnamilegacy/minio` + AWS SDK `2.44.4` | **RustFS**（Apache 2.0，MinIO 原生平替）、**SeaweedFS**（Apache 2.0，海量大对象友好）、**Garage**（边缘多活）、**Ceph RGW** | **存储底座去 MinIO 化 + `platform-storage` 双模式演进**：开发/默认部署转向 RustFS 或 SeaweedFS；将 `platform-storage` 演进为「单集群委托模式（复用存储原生纠删码/复制，削减应用层复杂度）」与「跨云联邦模式（保留故障域与仲裁）」可切换 |
| **可观测性与队列** | Jaeger v1（EOL） + OTel Agent + SkyWalking 残留 + RabbitMQ 3.x | **Jaeger v2**（基于 OTel Collector 原生 OTLP）/ **Grafana Tempo + Loki** + **RabbitMQ 4.x（Quorum Queues + Khepri）** | **全面收敛至 OTel 原生栈 + RabbitMQ 4.x**：彻底清理 SkyWalking 残留，Docker Compose 与部署指南升级至 Jaeger v2 与 RabbitMQ 4.x Quorum 队列 |
| **云原生与依赖治理** | 各模块独立 `pom.xml` + Compose + Shell 脚本 | **统一 `platform-bom`** + **Helm Chart / Kustomize** + **External Secrets Operator** | **先统一 BOM 再补齐 Helm Chart**：根目录建立统一版本清单消除依赖撕裂；提供标准 Helm Chart 与探针/PDB/KMS Secret 挂载模板，同时保留 `docker-compose` 给本地研发 |
| **Java 运行时与 PQC** | Java 21 + BouncyCastle + 实验性空占位 Suite | **JDK 25 LTS**（JEP 491/496/497/506 + Project Leyden AOT） | **直跃 JDK 25 LTS**：一次解决虚拟线程 Pinning、`ScopedValue` 上下文安全、AOT 启动加速，并以标准 JCA API 落地 `ML-DSA` / `ML-KEM` 双轨实验 |
| **认证与密钥边界** | 前端 `localStorage` JWT + 对称 HMAC512 单密钥刷新 | **HttpOnly Refresh Cookie 轮换** + **EdDSA/JWKS** + **WebAuthn Passkey** + **OIDC/SAML 联邦** | **分步消除浏览器明文 JWT**：引入短期内存 Access Token + `HttpOnly; SameSite=Lax` Refresh Token 轮换与重用吊销；在企业版路径补充 OIDC 与 Passkey |
| **智能合约与存证互操作** | `Storage.sol`/`Sharing.sol` + 专有 Signed ZIP v2 + 本地文件锁 Nonce | **OpenZeppelin AccessControl** + **分布式 Nonce Store** + **RFC 3161 TSA / W3C VC 2.0 / C2PA** | **先固内功再扩标准**：先加合约访问控制、消双份源码、Redis Nonce 锁解锁 K8s 滚动升级；再为 `platform-verifier` 与归档服务叠加 VC 2.0 与 RFC 3161 兼容封装 |
| **全文检索与前端工程** | MySQL `LIKE` + 主线程 WebCrypto + 手写请求 | **Meilisearch / OpenSearch** 异步索引 + **Web Workers** + **TanStack Query** + **Paraglide JS** | **异步外置检索 + 前端算力下沉**：文件元数据通过 Outbox 异步同步搜索引擎；WebCrypto/SHA-256 下沉至 Dedicated Web Worker Pool，释放主线程交互响应 |

---

## 4. 核心代码重构与演进蓝图

### 4.1 蓝图 A：后端核心上帝类垂直拆分与 ArchUnit 边界守卫

针对 `FileUploadServiceImpl`（4,826 行）和 `FileServiceImpl`（2,747 行）的膨胀问题，保持对外接口契约与 Controller 路由完全兼容，在 `backend-service` 内部按高内聚职责进行垂直拆解，并以 ArchUnit 测试固化架构边界：

```mermaid
flowchart TB
    subgraph "Controller & Facade Layer (稳定接口层)"
        FC["FileController / FileVersionController"]
        SC["ShareController / PublicShareController"]
    end

    subgraph "Upload Subdomain (拆分后的上传协作者)"
        DUS["DirectUploadSessionService<br/>(会话创建/校验/续传映射)"]
        DUF["DirectUploadFinalizationService<br/>(完成校验/幂等认领/落库)"]
        UCR["UploadCleanupRecoveryService<br/>(过期清理/人工对账恢复)"]
        LCU["LegacyChunkUploadService<br/>(后端代理兼容路径 - 标记日落)"]
    end

    subgraph "File & Share Subdomain (拆分后的核心协作者)"
        FCS["FileCommandService<br/>(状态流转/删除/配额协同)"]
        FVCS["FileVersionChainService<br/>(父子版本链派生)"]
        SCS["ShareCommandService<br/>(分享码生成/修改/撤销)"]
        SDMS["ShareDownloadMetadataService<br/>(公开/好友/认证下载元数据构建)"]
    end

    AG["ArchUnit ArchitectureTests<br/>(禁止跨子域环依赖 / 控制器直连 Mapper / 无锁定时任务)"]

    FC --> DUS & DUF & FCS & FVCS
    SC --> SCS & SDMS
    DUF --> UCR
    FC -.兼容开关.-> LCU
    AG -.CI 静态阻断检查.-> DUS & FCS & SCS
```

**ArchUnit 核心守卫规则（纳入 `backend-web` / `backend-service` 测试套件）**：
1. 禁止 `cn.flying.controller..` 直接注入或调用 `cn.flying.dao.mapper..`。
2. 禁止 `service.key`、`service.manifest`、`service.attestation`、`service.proof` 之间产生循环依赖。
3. 强制所有声明 `@Scheduled` 的数据库写/外部调用任务必须显式标注 `@DistributedLock` 或在方法内部通过受管 Lease / `SKIP LOCKED` 事务方法执行。

### 4.2 蓝图 B：多实例无状态化改造（Outbox + SSE + L1 Cache）

解决 D-1 中的单机隐含假设，使 `backend` 成为真正可任意水平扩容的无状态计算层：

```mermaid
sequenceDiagram
    participant B1 as "Backend Pod A (业务写入/调度)"
    participant DB as "MySQL (outbox_event)"
    participant MQ as "RabbitMQ 4.x"
    participant R as "Redis Pub/Sub"
    participant B2 as "Backend Pod B (持有用户 SSE)"
    participant C as "Browser Client"

    Note over B1,DB: 1. Outbox 两阶段 Claim-Send 修复
    B1->>DB: "TX1: UPDATE outbox_event SET status='CLAIMED', claim_token=?, lease_until=?<br/>WHERE status='PENDING' ... LIMIT 100 (SKIP LOCKED)"
    DB-->>B1: 返回本实例独占认领的事件列表
    B1->>MQ: 异步发送消息 (携带 X-Trace-ID & X-Tenant-ID)
    B1->>DB: "TX2 (REQUIRES_NEW): 标记 SENT 或更新退避重试时间"

    Note over B1,C: 2. SSE 跨节点扇出 & L1 缓存广播
    B1->>R: "PUBLISH sse:tenant:{tid} (targetUserId, eventPayload)"
    B1->>R: "PUBLISH cache:evict (tenantId, cacheName, key)"
    R-->>B1: 广播至所有 Pod
    R-->>B2: 广播至所有 Pod
    B2->>B2: 驱逐本地 Caffeine L1 对应条目
    B2->>C: "命中本地 emittersByTenant -> 推送 SSE 事件"
```

**关键实现要点**：
- **Outbox 认领机制**：新增 `claim_token`、`claimed_at`、`lease_until` 字段（Flyway 新迁移），将单条 `SELECT ... FOR UPDATE SKIP LOCKED` 改造为“短事务原子认领 + 独立发送与标记 + 过期租约回收（`status='CLAIMED' AND lease_until < NOW()`）”，兼顾零长事务占锁与多实例零重复拉取。
- **SSE 在线状态中心化**：`SseEmitterManager` 将 `onlineUsersByTenant` 迁至 Redis Hash/ZSet（结合心跳刷新 TTL），并保留本地 `emittersByTenant` 仅管理本机连接；`sendToUser` / `broadcastToTenant` 改为发布至 Redis 频道，由各节点过滤本地命中连接发送。
- **Caffeine L1 精准驱逐**：封装统一 `ClusterCacheInvalidator`，在服务写路径调用本地缓存清除时同步发布消息至 Redis 失效频道，实现秒级多节点 L1 视图同步。

### 4.3 蓝图 C：统一多模块 BOM 与 `platform-storage` 后 MinIO 演进

1. **统一依赖基线（`platform-bom`）**：
   - 在根项目下新增 `platform-bom/pom.xml`（继承 `spring-boot-starter-parent:4.1.2`），集中托管 `dubbo (3.3.7)`、`aws-sdk`、`netty`、`log4j2`、`protobuf`、`commons-lang3`、`commons-compress`、`resilience4j`、`testcontainers`、`jacoco`、`maven-failsafe-plugin` 版本，消除 5 个子项目间的传递依赖版本分歧。
2. **彻底摆脱对已归档 MinIO 的单一绑定**：
   - 排查并修复 `aws-sdk 2.57+` 在 Toxiproxy/长连接下触发的 `499 Client disconnected` 回归（检查 Netty HTTP Client 连接池 idle timeout / keep-alive 与 `expect-continue` 行为），将 `platform-storage` 与 `platform-backend` 的 AWS SDK 版本拉齐。
   - 在 `docker-compose.infra.yml` 与 CI `storage-test` 故障矩阵中引入 **RustFS**（或 **SeaweedFS S3**）真实容器测试矩阵，验证 presigned multipart、conditional copy（`If-Match`）与对象 checksum 在替代引擎上的严格语义一致性。
   - 拆解 `DistributedStorageServiceImpl`（2,217 行）与 `DirectUploadPromotionService`（2,159 行）为：`StorageReadRouter`、`DirectUploadOrchestrator`、`SameEndpointCopier`、`CrossEndpointStreamer`、`StorageClusterAdminService`，并为 `StandbyPoolManager` 与 `DomainRecoveryListener` 接入 Redisson 分布式锁。

### 4.4 蓝图 D：`platform-fisco` 合约加固与云原生 Nonce 治理

1. **合约权限加固与单源构建**：
   - 将 `Storage.sol` 中的 `storeFile`、`deleteFile`、`deleteFiles` 收敛至访问控制修饰器（`onlyOperator` 或 OpenZeppelin `AccessControl`），禁止非授权地址绕过平台写路径污染链上映射。
   - 将 `platform-fisco/src/main/contracts/` 确立为唯一规范合约目录，消除 `platform-fisco/contract/` 双份副本（构建脚本与 `contract_fingerprint.py` 仅指向唯一源），并提升合约版本至新语义版本以便注册表安全切换。
2. **分布式 Nonce 状态存储**：
   - 保留现有 `BsnBesuNonceStateStore` 接口抽象，新增基于 Redis Lua 脚本与 Fencing Token 的 `BsnBesuRedisNonceStateStore` 实现（或 MySQL 行锁实现），替代受限于单机文件系统的 `BsnBesuFileNonceStateStore`，彻底解除同 signer 在 Kubernetes 中滚动发布与多副本部署的互斥限制。
3. **链下事件索引器（可选增强）**：
   - 增设轻量级事件监听器消费 `FileStored`、`AttestationBatchStored`、`ShareCancelled` 等事件落库建索引，让链上对账与审计检索不再频繁消耗链节点读性能。

### 4.5 蓝图 E：JDK 25 LTS 升级与原生后量子（ML-DSA / ML-KEM）接入

- **运行时跃迁**：在 CI 验证全量模块（含 ByteBuddy、Dubbo、MyBatis Plus、FISCO SDK）兼容性后，将 Enforcer 从 `[21,22)` 升级至 JDK 25 LTS，运行时容器切换至 `eclipse-temurin:25-jre`。
- **上下文安全与启动优化**：
  - 使用 **JEP 506 `ScopedValue`** 重构 `TenantContext` 与 `AsyncConfiguration` 跨线程上下文传递（保持公共调用 API 兼容），消除虚拟线程场景下 `ThreadLocal` 潜在的内存滞留与父子线程复制成本。
  - 利用 **Project Leyden AOT 缓存**（在容器镜像构建阶段预训练 AOT Cache）缩短 Spring Boot + Dubbo 服务的冷启动时间。
- **激活后量子套件（对接 P3-3 `CryptoSuiteRegistry`）**：
  - `ROADMAP.md` P3-3 已明确为 `ML-DSA` 与 `ML-KEM` 预留闭集注册表与“不可跳过旧版证明”的迁移框架。基于 JDK 25 原生提供的 **JEP 497 (ML-DSA)** 与 **JEP 496 (ML-KEM)** 标准 JCA SPI，实现实验性混合签名（Ed25519 + ML-DSA-65 双签名或版本化证明头）与混合密钥封装（AES/Vault + ML-KEM-768），并通过独立兼容验证窗口确保历史 Signed Proof ZIP v2 永不降级失效。

### 4.6 蓝图 F：前端 Worker 化、组件解耦与会话安全升级

```mermaid
flowchart LR
    UI["Svelte 5 页面与队列视图<br/>(TanStack Query 缓存服务端状态)"] -->|"1. 调度任务 & 消费 grant-v1"| Q["精简后的下载/上传状态机"]
    Q -->|"2. Transferable ArrayBuffer<br/>零拷贝投递"| W["Dedicated Web Worker Pool<br/>(Framed AEAD v2 加解密 + SHA-256 哈希)"]
    W -->|"3. 解密后明文分片"| S["File System Access WritableStream<br/>(或 <=64 MiB 内存有界 Sink)"]
    API["ApiClient (内存 Access Token)"] -.同源/BFF 自动携带.-> CK["HttpOnly; SameSite=Lax<br/>Refresh Token Cookie (支持轮换与重用吊销)"]
```

- **算力卸载与队列解耦**：将 `download.svelte.ts`（1,587 行）拆分为纯状态机（进度/错误/重试）、`grant-v1` 凭证协调器与队列调度器；将 `framedAead.ts`、`crypto.ts` 中的密钥派生、AEAD 加解密与分片哈希运算移入 Dedicated Web Worker，通过 `Transferable` 对象避免大缓冲区主线程阻塞。
- **页面拆解与数据层升级**：拆解 `admin/files/+page.svelte`（1,252 行）和 `files/+page.svelte`（1,071 行）为独立的表格、筛选栏、分享与版本链弹窗组件；引入 `@tanstack/svelte-query` 统一文件列表、详情与租户管理的数据缓存、去重和乐观更新；引入编译期安全 i18n（如 Paraglide JS）替换硬编码文案，并补齐登录、直传、分享、平台控制面 Playwright 主链路 E2E 测试。
- **浏览器凭证安全收敛**：逐步移除 `localStorage`/`sessionStorage` 中的长期 JWT 存储，演进为“内存态短期 Access Token + `HttpOnly; Secure; SameSite=Lax` Refresh Cookie（服务端实现 Refresh Token Rotation 与家庭链重用吊销检测）”，同步预留 Passkey（WebAuthn）与租户 OIDC 联邦认证扩展点。

---

## 5. 分阶段演进路线图（Wave E1–E5）

演进过程严格沿用既有“小步独立 PR + exact-main 全量门禁 + 可回滚开关”机制，划分为 5 个波次推进：

```mermaid
flowchart LR
    E1["Wave E1 (1~2周)<br/>并发锁修复 & BOM & 遥测清理"] --> E2["Wave E2 (2~4周)<br/>存储/队列/追踪去EOL & K8s Helm"]
    E2 --> E3["Wave E3 (4~6周)<br/>上帝类拆分 & ArchUnit & 兼容路径日落"]
    E3 --> E4["Wave E4 (4~6周)<br/>JDK 25 LTS & 会话安全 & 前端 Worker 化"]
    E4 --> E5["Wave E5 (条件触发)<br/>全文检索 & VC/C2PA 互操作 & MCP Server"]
```

### 各波次实施范围与完成定义（DoD）

| 波次 | 预计周期 | 核心交付内容 | 前置依赖 | 验收门禁与回滚边界（DoD） |
| --- | --- | --- | --- | --- |
| **Wave E1**<br/>止血与一致性加固 | 1–2 周 | 1. 修复 `OutboxPublisher` 事务认领与超时回收<br/>2. `SseEmitterManager` 接入 Redis Pub/Sub 跨节点扇出与在线计数<br/>3. Caffeine L1 缓存接入 Redis 失效广播<br/>4. `Storage.sol` 补全 `onlyOperator` 并消除合约双份副本<br/>5. 新增 `platform-bom` 统一版本；清理 SkyWalking 残留及文档版本号漂移 | 无（可基于当前 `main` 并行开小步 PR） | 新增双实例并发集成测试证明 Outbox 零重复发送、SSE 跨实例可达、L1 跨节点驱逐生效；`mvn test` 与 `check_consistency.py` 全过；Redis 扇出支持开关降级 |
| **Wave E2**<br/>基础设施去 EOL 与云原生化 | 2–4 周 | 1. 定位修复 AWS SDK `2.57+` 回归；用 RustFS/SeaweedFS 容器矩阵替换 `bitnamilegacy/minio`<br/>2. 升级 Jaeger v2 与 RabbitMQ 4.x（Quorum Queues + Khepri），升级 Nacos 至 `2.5+`<br/>3. 新增 `BsnBesuRedisNonceStateStore` 解锁多实例滚动更新<br/>4. 交付 Helm Chart / Kustomize 编排（含探针、PDB、HPA、Vault External Secrets）<br/>5. 收口 P6 安全门禁（Semgrep/Trivy/Slither 分阶段阻断 + Cosign 镜像签名） | Wave E1（`platform-bom` 与无状态基线） | RustFS/SeaweedFS 通过全部 `DirectUpload*MinioIT` 与 Toxiproxy 故障矩阵且零跳过；Helm chart 通过 `helm lint` 与 KinD/k3s smoke 部署验证；旧 Compose 保留兼容分支 |
| **Wave E3**<br/>核心重构与架构守卫 | 4–6 周 | 1. 拆解 `FileUploadServiceImpl`、`FileServiceImpl`、`DistributedStorageServiceImpl`、`DirectUploadPromotionService`、`DefaultProofVerifier` 及前端超大 Store/页面<br/>2. 引入 ArchUnit（与 Spring Modulith 结构测试）纳入 `test.yml` 阻断门禁<br/>3. 发布[兼容路径日落计划](legacy-sunset-plan)（后端代理上传、`proof-bundle.v1.1` 与 `plaintext-v0` 运行时开关及指标），并落地 `STORAGE_MODE=DELEGATED` 与 Redisson 分布式锁 | Wave E2 | 重构期间所有既有单测、集成测试、OpenAPI 合同零破坏性漂移；新增 ArchUnit 测试通过；核心巨型类均拆解至合理职责单元（单文件显著瘦身） |
| **Wave E4**<br/>运行时、认证与前端跃迁<br/>（已完成） | 4–6 周 | 1. 升级 JDK 25 LTS（JEP 491/506 `ScopedValue` 重构 `TenantContext` 与 `AsyncConfiguration`，容器与 `scripts/build-aot-cache.sh` 接入 Project Leyden AOT 缓存）<br/>2. 实现 `CryptoSuiteRegistry` 下的原生 JDK 25 `ML-DSA-65`（JEP 497）与 `ML-KEM-768`（JEP 496）双轨实验提供者<br/>3. 升级短期内存 Access Token + `HttpOnly; SameSite=Lax` Refresh Cookie 原子轮换与家族重放吊销（`AUTH_SESSION_MODE=DUAL|COOKIE|LEGACY`），预留 `WebAuthnPasskeyProvider` / `TenantOidcFederationProvider` SPI 与 `/api/v1/auth/capabilities`<br/>4. 前端落地 `CryptoWorkerPool`（`Transferable ArrayBuffer`）、`@tanstack/svelte-query` v6、`@inlang/paraglide-js` 编译期 i18n 与核心 Playwright E2E 套件 | Wave E3 | JDK 25 CI 全量测试与容器镜像验证通过；Ed25519 存证合同保持 100% 向后兼容；Refresh 重用检测与前端 XSS/E2E 回归全部绿灯；支持新旧会话模式灰度切换 |
| **Wave E5**<br/>生态互操作与 AI-Native | 条件触发 | 1. 基于 Outbox 异步同步 Meilisearch / OpenSearch 替代 `LIKE` 检索<br/>2. 支持 RFC 3161 TSA、W3C VC 2.0 签发与 C2PA 内容凭证互操作<br/>3. 基于 Nacos 3.x / Dubbo Triple 暴露只读受控 MCP Server（证据核验与审计查询）<br/>4. 按需接入上传前/异步 DLP 敏感数据扫描与冷热分层归档 | Wave E4（及明确业务/合规触发） | 检索延迟与同步一致性满足独立压测基线；MCP 工具严格遵循最小权限、租户隔离与只读白名单；VC/TSA 导出与本地验证保持双向兼容 |

---

## 6. 演进守护原则（Architecture Guardrails）

在全部 E1–E5 演进周期中，任何 PR 均须遵守以下刚性边界，防止重构引入回归：

1. **契约与证据优先**：所有演进均不得破坏现有 OpenAPI 契约与 `generated.ts` 同步；任何性能或稳定性结论须基于同环境指纹测试或 exact-main CI 运行结果，不以局部验证推论全局无风险。
2. **哈希与密码语义零混淆**：严守 `contentHash`、`chainRecordId`、`manifestHash`、`cipherHash`、`merkleRoot` 的严格语义边界；后量子与标准互操作演进必须走版本化升级与双轨验证窗口，绝不修改历史已签发 Ed25519 Signed Proof ZIP v2 的验证结果。
3. **数据库与存储不可逆操作红线**：Flyway 迁移坚持只增不改已发布脚本；对象存储清理必须在引用 census 与保护窗口校验通过后执行。
4. **先边界后拆分**：在 ArchUnit 守卫下先完成模块内部高内聚重构与多实例无状态化，再评估任何物理服务边界调整，避免无谓增加分布式运维复杂度。
5. **渐进灰度与可回滚**：认证模式切换、Outbox 认领模型、存储托管委托模式与 JDK 25 运行时切换均需通过配置开关与独立兼容性回归矩阵护航，确保单步异常可快速回退。
