package cn.flying.storage.service;

import cn.flying.platformapi.constant.Result;
import cn.flying.storage.config.FaultDomainConfig;
import cn.flying.storage.config.NodeConfig;
import cn.flying.storage.config.StorageProperties;
import cn.flying.storage.core.FaultDomainManager;
import cn.flying.storage.core.S3ClientManager;
import cn.flying.storage.core.S3Monitor;
import cn.flying.storage.event.NodeTopologyChangeEvent;
import cn.flying.storage.health.ConsistencyRepairHealthIndicator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for delegated storage mode short-circuits and Redisson distributed lock protection
 * on scheduled storage coordination tasks.
 */
@ExtendWith(MockitoExtension.class)
class StorageDelegationAndLockTest {

    @Mock
    private FaultDomainManager faultDomainManager;

    @Mock
    private S3Monitor s3Monitor;

    @Mock
    private S3ClientManager clientManager;

    @Mock
    private DegradedWriteTracker degradedWriteTracker;

    @Mock
    private ConsistencyRepairService repairService;

    @Mock
    private RebalanceService rebalanceService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private ObjectProvider<RedissonClient> redissonClientProvider;

    @Mock
    private RLock rLock;

    @Test
    @DisplayName("StorageProperties delegated mode enforces factor=1, quorum=1, and disables standby")
    void storagePropertiesDelegatedModeSemantics() {
        StorageProperties properties = new StorageProperties();
        properties.setMode(StorageProperties.StorageMode.DELEGATED);
        properties.setActiveDomains(List.of("domain-a", "domain-b"));
        properties.setStandbyDomain("standby");
        properties.getDegradedWrite().setEnabled(true);
        properties.getDegradedWrite().setTrackForSync(false);

        assertThat(properties.isDelegatedMode()).isTrue();
        assertThat(properties.getEffectiveReplicationFactor()).isEqualTo(1);
        assertThat(properties.getEffectiveQuorum()).isEqualTo(1);
        assertThat(properties.isStandbyEnabled()).isFalse();

        // Delegated mode skips degraded-write tracking validation and single-domain dev warnings
        properties.validate();
    }

    @Test
    @DisplayName("ConsistencyRepairHealthIndicator reports UP/DEGRADED/DOWN/UNKNOWN in delegated mode")
    void consistencyHealthIndicatorReportsDelegatedUp() {
        StorageProperties properties = new StorageProperties();
        properties.setMode(StorageProperties.StorageMode.DELEGATED);
        ConsistencyRepairHealthIndicator indicator = new ConsistencyRepairHealthIndicator();
        ReflectionTestUtils.setField(indicator, "storageProperties", properties);
        ReflectionTestUtils.setField(indicator, "faultDomainManager", faultDomainManager);
        ReflectionTestUtils.setField(indicator, "s3Monitor", s3Monitor);

        when(faultDomainManager.getActiveDomains()).thenReturn(List.of());
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);

        when(faultDomainManager.getActiveDomains()).thenReturn(List.of("domain-a"));
        when(faultDomainManager.getNodesInDomain("domain-a")).thenReturn(Set.of("node-a", "node-b"));

        when(s3Monitor.isNodeOnline("node-a")).thenReturn(true);
        when(s3Monitor.isNodeOnline("node-b")).thenReturn(true);
        Health upHealth = indicator.health();
        assertThat(upHealth.getStatus()).isEqualTo(Status.UP);
        assertThat(upHealth.getDetails()).containsEntry("mode", "delegated");

        when(s3Monitor.isNodeOnline("node-b")).thenReturn(false);
        assertThat(indicator.health().getStatus()).isEqualTo(new Status("DEGRADED"));

        when(s3Monitor.isNodeOnline("node-a")).thenReturn(false);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    @DisplayName("ConsistencyRepairService and RebalanceService short-circuit in delegated mode")
    void repairAndRebalanceShortCircuitInDelegatedMode() {
        StorageProperties properties = new StorageProperties();
        properties.setMode(StorageProperties.StorageMode.DELEGATED);

        ConsistencyRepairService repair = new ConsistencyRepairService();
        ReflectionTestUtils.setField(repair, "storageProperties", properties);
        ReflectionTestUtils.setField(repair, "repairEnabled", true);
        repair.scheduledRepair();
        assertThat(repair.repairAllDomains().filesChecked).isZero();
        assertThat(repair.scheduleImmediateRepairByNodesDetailedAsync("tenant/1/sha256:aa", "a", "b").join().status())
                .isEqualTo(ConsistencyRepairService.ImmediateRepairStatus.PREREQUISITE_UNAVAILABLE);

        RebalanceService rebalance = new RebalanceService();
        ReflectionTestUtils.setField(rebalance, "storageProperties", properties);
        ReflectionTestUtils.setField(rebalance, "rebalanceEnabled", true);
        rebalance.onTopologyChange(new NodeTopologyChangeEvent(
                this, "node-a", NodeTopologyChangeEvent.TopologyChangeType.NODE_OFFLINE, "domain-a"));
        rebalance.scheduleRebalance("node-a", RebalanceService.RebalanceType.MIGRATE_FROM_FAILED);
        assertThat(rebalance.triggerManualRebalance("domain-a")).isNull();
        verify(redissonClient, never()).getLock(anyString());
    }

    @Test
    @DisplayName("DistributedStorageServiceImpl writes single node and skips degraded-write tracking in delegated mode")
    void distributedStorageStoreFileChunkSkipsDegradedTrackingInDelegatedMode() {
        StorageProperties properties = new StorageProperties();
        properties.setMode(StorageProperties.StorageMode.DELEGATED);
        properties.setActiveDomains(List.of("domain-a", "domain-b"));
        NodeConfig nodeA = new NodeConfig();
        nodeA.setName("node-a");
        properties.setNodes(List.of(nodeA));

        DistributedStorageServiceImpl service = new DistributedStorageServiceImpl();
        var executor = Executors.newSingleThreadExecutor();
        try {
            ReflectionTestUtils.setField(service, "storageProperties", properties);
            ReflectionTestUtils.setField(service, "faultDomainManager", faultDomainManager);
            ReflectionTestUtils.setField(service, "s3Monitor", s3Monitor);
            ReflectionTestUtils.setField(service, "clientManager", clientManager);
            ReflectionTestUtils.setField(service, "degradedWriteTracker", degradedWriteTracker);
            ReflectionTestUtils.setField(service, "consistencyRepairService", repairService);
            ReflectionTestUtils.setField(service, "bucketSupport", new StorageBucketSupport());
            ReflectionTestUtils.setField(service, "uploadExecutor", executor);

            S3Client s3Client = mock(S3Client.class);
            when(faultDomainManager.getTargetNodes("hash-1")).thenReturn(List.of("node-a", "node-b"));
            when(s3Monitor.isNodeOnline("node-a")).thenReturn(true);
            when(clientManager.getClient("node-a")).thenReturn(s3Client);
            when(s3Client.headBucket(any(HeadBucketRequest.class))).thenReturn(HeadBucketResponse.builder().build());
            when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                    .thenReturn(PutObjectResponse.builder().eTag("etag").build());

            Result<String> result = service.storeFileChunk("payload".getBytes(StandardCharsets.UTF_8), "hash-1");

            assertThat(result.isSuccess()).isTrue();
            verify(degradedWriteTracker, never()).recordAuthoritativeDegradedWrite(anyString(), any(), any());
            verify(repairService, never()).scheduleImmediateRepairByNodesAsync(anyString(), anyString(), anyString());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("StandbyPoolManager uses Redisson distributed lock and skips in delegated mode")
    void standbyPoolManagerDistributedLockAndDelegatedMode() throws InterruptedException {
        StorageProperties properties = new StorageProperties();
        properties.setMode(StorageProperties.StorageMode.FEDERATED);
        StandbyPoolManager manager = new StandbyPoolManager();
        ReflectionTestUtils.setField(manager, "faultDomainManager", faultDomainManager);
        ReflectionTestUtils.setField(manager, "s3Monitor", s3Monitor);
        ReflectionTestUtils.setField(manager, "storageProperties", properties);
        ReflectionTestUtils.setField(manager, "eventPublisher", eventPublisher);
        ReflectionTestUtils.setField(manager, "redissonClientProvider", redissonClientProvider);

        when(faultDomainManager.isUsingFaultDomains()).thenReturn(true);
        when(faultDomainManager.isStandbyEnabled()).thenReturn(true);
        when(redissonClientProvider.getIfAvailable()).thenReturn(redissonClient);
        when(redissonClient.getLock("storage:standby:promote:lock")).thenReturn(rLock);

        // 1. Lock busy -> skip
        when(rLock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(false);
        manager.checkDomainHealthAndPromote();
        verify(faultDomainManager, never()).getActiveDomains();

        // 2. Lock acquired -> runs and unlocks
        when(rLock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(faultDomainManager.getActiveDomains()).thenReturn(List.of("domain-a"));
        when(faultDomainManager.countHealthyNodesInDomain("domain-a")).thenReturn(0);
        FaultDomainConfig cfg = new FaultDomainConfig();
        cfg.setMinNodes(1);
        when(faultDomainManager.getDomainConfig("domain-a")).thenReturn(cfg);
        when(faultDomainManager.getHealthyStandbyNodes()).thenReturn(List.of("standby-1"));
        when(faultDomainManager.changeNodeDomain("standby-1", "domain-a")).thenReturn(true);

        manager.checkDomainHealthAndPromote();
        verify(rLock).unlock();
        verify(eventPublisher).publishEvent(any(NodeTopologyChangeEvent.class));

        // 3. Lease expired before unlock -> handled without throwing
        doThrow(new IllegalMonitorStateException("expired")).when(rLock).unlock();
        manager.checkDomainHealthAndPromote();

        // 4. Interrupted -> preserves interrupt flag
        when(rLock.tryLock(0L, TimeUnit.SECONDS)).thenThrow(new InterruptedException("stop"));
        manager.checkDomainHealthAndPromote();
        assertThat(Thread.interrupted()).isTrue();

        // 5. Redis runtime exception -> falls back to unlocked evaluation
        doThrow(new IllegalStateException("redis down")).when(rLock).tryLock(0L, TimeUnit.SECONDS);
        manager.checkDomainHealthAndPromote();
        verify(faultDomainManager, org.mockito.Mockito.times(3)).getActiveDomains();

        // 6. Delegated mode -> immediate short-circuit
        properties.setMode(StorageProperties.StorageMode.DELEGATED);
        manager.checkDomainHealthAndPromote();
    }

    @Test
    @DisplayName("DomainRecoveryListener uses Redisson distributed lock and skips in delegated mode")
    void domainRecoveryListenerDistributedLockAndDelegatedMode() throws InterruptedException {
        StorageProperties properties = new StorageProperties();
        properties.setMode(StorageProperties.StorageMode.FEDERATED);
        properties.getDegradedWrite().setTrackForSync(true);

        DomainRecoveryListener listener = new DomainRecoveryListener();
        ReflectionTestUtils.setField(listener, "degradedWriteTracker", degradedWriteTracker);
        ReflectionTestUtils.setField(listener, "faultDomainManager", faultDomainManager);
        ReflectionTestUtils.setField(listener, "repairService", repairService);
        ReflectionTestUtils.setField(listener, "storageProperties", properties);
        ReflectionTestUtils.setField(listener, "s3Monitor", s3Monitor);
        ReflectionTestUtils.setField(listener, "redissonClientProvider", redissonClientProvider);

        when(redissonClientProvider.getIfAvailable()).thenReturn(redissonClient);
        when(redissonClient.getLock("storage:domain:recovery:lock")).thenReturn(rLock);

        // 1. Lock busy -> skips claiming pending syncs
        when(rLock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(false);
        listener.checkPendingSyncs();
        verify(degradedWriteTracker, never()).claimPendingSyncs();

        // 2. Lock acquired -> claims pending syncs and unlocks
        when(rLock.tryLock(0L, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(degradedWriteTracker.claimPendingSyncs()).thenReturn(List.of());
        listener.checkPendingSyncs();
        verify(degradedWriteTracker).claimPendingSyncs();
        verify(rLock).unlock();

        // 3. Redis runtime exception -> falls back to unlocked batch sync
        when(rLock.tryLock(0L, TimeUnit.SECONDS)).thenThrow(new IllegalStateException("redis down"));
        listener.checkPendingSyncs();
        verify(degradedWriteTracker, org.mockito.Mockito.times(2)).claimPendingSyncs();

        // 4. Delegated mode -> skips event and scheduled check
        properties.setMode(StorageProperties.StorageMode.DELEGATED);
        listener.onNodeTopologyChange(new NodeTopologyChangeEvent(
                this, "node-a", NodeTopologyChangeEvent.TopologyChangeType.NODE_ONLINE, "domain-a"));
        listener.checkPendingSyncs();
    }
}
