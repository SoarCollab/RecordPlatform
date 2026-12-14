package cn.flying.storage.service;

import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.constant.ResultEnum;
import cn.flying.platformapi.response.StorageCapacityVO;
import cn.flying.platformapi.response.StorageDomainCapacityVO;
import cn.flying.platformapi.response.StorageNodeCapacityVO;
import cn.flying.storage.config.NodeConfig;
import cn.flying.storage.config.StorageProperties;
import cn.flying.storage.core.FaultDomainManager;
import cn.flying.storage.core.S3ClientManager;
import cn.flying.storage.core.S3Monitor;
import cn.flying.storage.tenant.TenantContextUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provides cluster health, Prometheus capacity aggregation, chunk placement inspection, and rebalance operations.
 */
@Component
public class StorageClusterAdminService {

    private static final Logger log = LoggerFactory.getLogger(StorageClusterAdminService.class);

    private final S3ClientManager clientManager;
    private final S3Monitor s3Monitor;
    private final StorageProperties storageProperties;
    private final FaultDomainManager faultDomainManager;
    private final RebalanceService rebalanceService;
    private final DegradedWriteTracker degradedWriteTracker;

    /** Creates the storage cluster admin collaborator. */
    public StorageClusterAdminService(
            S3ClientManager clientManager,
            S3Monitor s3Monitor,
            StorageProperties storageProperties,
            FaultDomainManager faultDomainManager,
            RebalanceService rebalanceService,
            DegradedWriteTracker degradedWriteTracker
    ) {
        this.clientManager = clientManager;
        this.s3Monitor = s3Monitor;
        this.storageProperties = storageProperties;
        this.faultDomainManager = faultDomainManager;
        this.rebalanceService = rebalanceService;
        this.degradedWriteTracker = degradedWriteTracker;
    }

    /** Returns the count of pending degraded writes awaiting synchronization. */
    public Result<Long> getDegradedWriteCount() {
        return Result.success(degradedWriteTracker.getPendingCount());
    }

    /** Returns online/offline health state for all enabled storage nodes. */
    public Result<Map<String, Boolean>> getClusterHealth() {
        Set<String> onlineNodes = s3Monitor.getOnlineNodes();
        Map<String, Boolean> nodeStatus = new LinkedHashMap<>();

        List<NodeConfig> nodes = storageProperties.getNodes();
        if (!CollectionUtils.isEmpty(nodes)) {
            for (NodeConfig node : nodes) {
                if (Boolean.TRUE.equals(node.getEnabled())) {
                    nodeStatus.put(node.getName(), onlineNodes.contains(node.getName()));
                }
            }
        }

        return Result.success(nodeStatus);
    }

    /** Aggregates node and domain disk capacity from S3Monitor Prometheus metrics. */
    public Result<StorageCapacityVO> getStorageCapacity() {
        try {
            List<NodeConfig> configuredNodes = storageProperties.getNodes();
            if (CollectionUtils.isEmpty(configuredNodes)) {
                return Result.success(emptyStorageCapacitySnapshot());
            }

            List<NodeConfig> enabledNodes = configuredNodes.stream()
                    .filter(node -> Boolean.TRUE.equals(node.getEnabled()))
                    .toList();
            if (enabledNodes.isEmpty()) {
                return Result.success(emptyStorageCapacitySnapshot());
            }

            long totalCapacityBytes = 0L;
            long usedCapacityBytes = 0L;
            boolean degraded = false;
            List<StorageNodeCapacityVO> nodeSummaries = new ArrayList<>();
            Map<String, DomainCapacityAccumulator> domainAccumulator = new LinkedHashMap<>();

            for (NodeConfig node : enabledNodes) {
                String nodeName = node.getName();
                String faultDomain = (node.getFaultDomain() == null || node.getFaultDomain().isBlank())
                        ? "UNKNOWN"
                        : node.getFaultDomain();
                boolean online = s3Monitor.isNodeOnline(nodeName);
                S3Monitor.NodeMetrics nodeMetrics = s3Monitor.getNodeMetrics(nodeName);

                long nodeTotalBytes = 0L;
                long nodeUsedBytes = 0L;
                if (nodeMetrics != null
                        && nodeMetrics.getDiskTotalBytes() != null
                        && nodeMetrics.getDiskUsedBytes() != null
                        && nodeMetrics.getDiskTotalBytes() > 0) {
                    nodeTotalBytes = nodeMetrics.getDiskTotalBytes();
                    nodeUsedBytes = Math.max(0L, Math.min(nodeTotalBytes, nodeMetrics.getDiskUsedBytes()));
                } else {
                    degraded = true;
                }

                totalCapacityBytes += nodeTotalBytes;
                usedCapacityBytes += nodeUsedBytes;

                nodeSummaries.add(new StorageNodeCapacityVO(
                        nodeName,
                        faultDomain,
                        online,
                        nodeTotalBytes,
                        nodeUsedBytes,
                        calculateUsagePercent(nodeUsedBytes, nodeTotalBytes)
                ));

                DomainCapacityAccumulator accumulator = domainAccumulator.computeIfAbsent(
                        faultDomain,
                        key -> new DomainCapacityAccumulator()
                );
                accumulator.nodeCount++;
                if (online) {
                    accumulator.onlineNodeCount++;
                }
                accumulator.totalCapacityBytes += nodeTotalBytes;
                accumulator.usedCapacityBytes += nodeUsedBytes;
            }

            nodeSummaries.sort(Comparator.comparing(StorageNodeCapacityVO::nodeName));
            List<StorageDomainCapacityVO> domainSummaries = new ArrayList<>();
            for (Map.Entry<String, DomainCapacityAccumulator> entry : domainAccumulator.entrySet()) {
                DomainCapacityAccumulator aggregate = entry.getValue();
                domainSummaries.add(new StorageDomainCapacityVO(
                        entry.getKey(),
                        aggregate.nodeCount,
                        aggregate.onlineNodeCount,
                        aggregate.totalCapacityBytes,
                        aggregate.usedCapacityBytes,
                        calculateUsagePercent(aggregate.usedCapacityBytes, aggregate.totalCapacityBytes)
                ));
            }
            domainSummaries.sort(Comparator.comparing(StorageDomainCapacityVO::domainName));

            long availableCapacityBytes = Math.max(0L, totalCapacityBytes - usedCapacityBytes);
            String source = degraded ? "prometheus-partial" : "prometheus";

            return Result.success(new StorageCapacityVO(
                    totalCapacityBytes,
                    usedCapacityBytes,
                    availableCapacityBytes,
                    degraded,
                    source,
                    nodeSummaries,
                    domainSummaries
            ));
        } catch (Exception e) {
            log.error("Failed to aggregate storage capacity", e);
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, null);
        }
    }

    /** Returns health summaries grouped by active and standby fault domains. */
    public Result<Map<String, Map<String, Object>>> getDomainHealth() {
        Map<String, Map<String, Object>> domainHealth = new LinkedHashMap<>();

        List<String> allDomains = new ArrayList<>(faultDomainManager.getActiveDomains());
        if (storageProperties.isStandbyEnabled()) {
            allDomains.add(storageProperties.getStandbyDomain());
        }

        for (String domainName : allDomains) {
            Map<String, Object> domainInfo = new LinkedHashMap<>();

            Set<String> nodesInDomain = faultDomainManager.getNodesInDomain(domainName);
            int totalNodes = nodesInDomain.size();
            int healthyNodes = faultDomainManager.countHealthyNodesInDomain(domainName);

            domainInfo.put("totalNodes", totalNodes);
            domainInfo.put("healthyNodes", healthyNodes);

            String status;
            if (totalNodes == 0) {
                status = "empty";
            } else if (healthyNodes == totalNodes) {
                status = "healthy";
            } else if (healthyNodes > 0) {
                status = "degraded";
            } else {
                status = "down";
            }
            domainInfo.put("status", status);

            Map<String, Boolean> nodeStatus = new LinkedHashMap<>();
            for (String nodeName : nodesInDomain) {
                nodeStatus.put(nodeName, s3Monitor.isNodeOnline(nodeName));
            }
            domainInfo.put("nodes", nodeStatus);

            domainHealth.put(domainName, domainInfo);
        }

        return Result.success(domainHealth);
    }

    /** Probes candidate nodes to locate physical nodes currently holding the specified chunk. */
    public Result<List<String>> getChunkLocations(String chunkHash) {
        if (chunkHash == null || chunkHash.isEmpty()) {
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        List<String> candidateNodes = faultDomainManager.getCandidateNodes(chunkHash);
        if (candidateNodes.isEmpty()) {
            return Result.success(Collections.emptyList());
        }

        List<String> actualLocations = new ArrayList<>();
        String objectPath = TenantContextUtil.buildTenantObjectPath(chunkHash);

        for (String nodeName : candidateNodes) {
            if (!s3Monitor.isNodeOnline(nodeName)) {
                continue;
            }

            S3Client client = clientManager.getClient(nodeName);
            if (client == null) {
                continue;
            }

            try {
                client.headObject(HeadObjectRequest.builder()
                        .bucket(nodeName)
                        .key(objectPath)
                        .build());
                actualLocations.add(nodeName);
            } catch (NoSuchKeyException e) {
                log.debug("Chunk {} not present on node {}", chunkHash, nodeName);
            } catch (Exception e) {
                log.warn("Failed to inspect chunk {} on node {}: {}", chunkHash, nodeName, e.getMessage());
            }
        }

        return Result.success(actualLocations);
    }

    /** Triggers manual rebalance for a target domain or across all active domains. */
    public Result<String> triggerRebalance(String targetDomain) {
        try {
            String taskId = rebalanceService.triggerManualRebalance(targetDomain);
            if (taskId == null) {
                if (storageProperties != null && storageProperties.isDelegatedMode()) {
                    return Result.error(ResultEnum.FILE_SERVICE_ERROR,
                            "当前处于 DELEGATED 存储模式，再平衡由底层集群托管");
                }
                return Result.error(ResultEnum.FILE_SERVICE_ERROR, "再平衡功能已禁用");
            }
            return Result.success(taskId);
        } catch (Exception e) {
            log.error("Failed to trigger manual rebalance: {}", e.getMessage(), e);
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, null);
        }
    }

    /** Returns the latest local or Redis-persisted rebalance status snapshot. */
    public Result<Map<String, Object>> getRebalanceStatus() {
        try {
            RebalanceService.RebalanceStatus status = rebalanceService.getStatus();
            Map<String, Object> statusMap = new LinkedHashMap<>();

            statusMap.put("running", status.isRunning());
            statusMap.put("success", status.isSuccess());
            statusMap.put("type", status.getType() != null ? status.getType().name() : null);
            statusMap.put("triggerNode", status.getTriggerNode());
            statusMap.put("startTime", status.getStartTime() != null ? status.getStartTime().toString() : null);
            statusMap.put("endTime", status.getEndTime() != null ? status.getEndTime().toString() : null);
            statusMap.put("migratedCount", status.getMigratedCount().get());
            statusMap.put("failedCount", status.getFailedCount().get());
            statusMap.put("error", status.getError());

            return Result.success(statusMap);
        } catch (Exception e) {
            log.error("Failed to read rebalance status: {}", e.getMessage(), e);
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, null);
        }
    }

    private StorageCapacityVO emptyStorageCapacitySnapshot() {
        return new StorageCapacityVO(
                0L,
                0L,
                0L,
                true,
                "prometheus-no-nodes",
                List.of(),
                List.of()
        );
    }

    private double calculateUsagePercent(long usedBytes, long totalBytes) {
        if (totalBytes <= 0) {
            return 0D;
        }
        return Math.min(100D, (usedBytes * 100D) / totalBytes);
    }

    private static final class DomainCapacityAccumulator {
        private int nodeCount;
        private int onlineNodeCount;
        private long totalCapacityBytes;
        private long usedCapacityBytes;
    }
}
