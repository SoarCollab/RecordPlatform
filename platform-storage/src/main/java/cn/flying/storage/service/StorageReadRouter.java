package cn.flying.storage.service;

import cn.flying.platformapi.constant.Result;
import cn.flying.platformapi.constant.ResultEnum;
import cn.flying.platformapi.response.StorageObjectHeadVO;
import cn.flying.storage.core.FaultDomainManager;
import cn.flying.storage.core.S3ClientManager;
import cn.flying.storage.core.S3Monitor;
import cn.flying.storage.tenant.TenantContextUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Routes S3 chunk reads, presigned download URL generation, and object HEAD lookups across fault-domain replicas.
 */
@Component
public class StorageReadRouter {

    private static final Logger log = LoggerFactory.getLogger(StorageReadRouter.class);
    private static final int EXPIRY_HOURS = 24;
    private static final long MAX_IN_MEMORY_FILE_SIZE = 100 * 1024 * 1024L;
    private static final int BUFFER_SIZE = 8192;
    private static final String METADATA_FILE_HASH = "file-hash";
    private static final String METADATA_TENANT_ID = "tenant-id";

    private final S3ClientManager clientManager;
    private final S3Monitor s3Monitor;
    private final FaultDomainManager faultDomainManager;

    /** Creates the fault-domain-aware storage read router. */
    public StorageReadRouter(
            S3ClientManager clientManager,
            S3Monitor s3Monitor,
            FaultDomainManager faultDomainManager
    ) {
        this.clientManager = clientManager;
        this.s3Monitor = s3Monitor;
        this.faultDomainManager = faultDomainManager;
    }

    /** Downloads bounded chunk bytes for each requested path/hash pair. */
    public Result<List<byte[]>> getFileListByHash(List<String> filePathList, List<String> fileHashList) {
        if (CollectionUtils.isEmpty(filePathList) || CollectionUtils.isEmpty(fileHashList)) {
            log.warn("Empty hash/path list passed to getFileListByHash");
            return Result.success(null);
        }
        if (filePathList.size() != fileHashList.size()) {
            log.error("filePathList and fileHashList must have identical sizes");
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        List<byte[]> result = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < filePathList.size(); i++) {
            String filePath = filePathList.get(i);
            String fileHash = fileHashList.get(i);
            try {
                Optional<byte[]> fileOpt = getFileByHashInternal(filePath, fileHash);
                fileOpt.ifPresent(result::add);
                if (fileOpt.isEmpty()) {
                    log.warn("Object not found for path={}, hash={}", filePath, fileHash);
                    errors.add(filePath + ": object not found or exceeds in-memory limit");
                }
            } catch (RuntimeException e) {
                log.error("Failed to retrieve object path={}, hash={}: {}", filePath, fileHash, e.getMessage());
                errors.add(filePath + ": " + e.getMessage());
            } catch (Exception e) {
                log.error("Unexpected error retrieving path={}, hash={}", filePath, fileHash, e);
                errors.add(filePath + ": Unexpected error - " + e.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            log.warn("Partial failure in getFileListByHash ({} error(s)): {}", errors.size(), errors);
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, result);
        }
        return Result.success(result);
    }

    /** Generates presigned GET URLs for each requested chunk path/hash pair. */
    public Result<List<String>> getFileUrlListByHash(List<String> filePathList, List<String> fileHashList) {
        if (CollectionUtils.isEmpty(filePathList) || CollectionUtils.isEmpty(fileHashList)) {
            log.warn("Empty hash/path list passed to getFileUrlListByHash");
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }
        if (filePathList.size() != fileHashList.size()) {
            log.error("filePathList and fileHashList must have identical sizes");
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        List<String> result = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < filePathList.size(); i++) {
            String filePath = filePathList.get(i);
            String fileHash = fileHashList.get(i);
            try {
                Optional<String> urlOpt = getPresignedUrlInternal(filePath, fileHash);
                urlOpt.ifPresent(result::add);
                if (urlOpt.isEmpty()) {
                    log.warn("Failed to generate presigned URL for path={}, hash={}", filePath, fileHash);
                    errors.add(filePath + ": URL generation failed");
                }
            } catch (Exception e) {
                log.error("Unexpected error generating presigned URL for path={}, hash={}", filePath, fileHash, e);
                errors.add(filePath + ": Unexpected error - " + e.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            log.warn("Partial failure in getFileUrlListByHash ({} error(s)): {}", errors.size(), errors);
            return Result.error(ResultEnum.FILE_SERVICE_ERROR, result);
        }
        return Result.success(result);
    }

    /** Queries S3 HEAD metadata across candidate replica nodes without downloading object bytes. */
    public Result<StorageObjectHeadVO> headObject(String filePath, String fileHash) {
        if (filePath == null || filePath.isBlank() || fileHash == null || fileHash.isBlank()) {
            log.warn("Invalid headObject params: hasPath={}, hasHash={}",
                    filePath != null && !filePath.isBlank(), fileHash != null && !fileHash.isBlank());
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        TenantContextUtil.ParsedChunkPath parsedPath = TenantContextUtil.parseChunkPath(filePath);
        if (parsedPath == null) {
            log.error("Invalid chunk path format in headObject");
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        if (!fileHash.equals(parsedPath.objectName())) {
            log.error("Requested hash does not match parsed path object identity in headObject");
            return Result.error(ResultEnum.PARAM_IS_INVALID, null);
        }

        List<String> candidateNodes = getReadCandidateNodes(fileHash, parsedPath);
        if (candidateNodes.isEmpty()) {
            log.error("No candidate nodes available for headObject");
            return Result.error(ResultEnum.FILE_SERVICE_ERROR,
                    StorageObjectHeadVO.missing(filePath, fileHash, parsedPath.tenantId()));
        }

        String objectPath = parsedPath.objectPath();
        boolean unavailableObserved = false;
        String primaryNode = faultDomainManager.selectBestNodeForRead(candidateNodes);
        if (primaryNode != null) {
            HeadLookupResult lookup = tryHeadObjectFromNode(
                    primaryNode, objectPath, filePath, fileHash, parsedPath.tenantId());
            if (lookup.status() == HeadLookupStatus.FOUND) {
                return Result.success(lookup.head());
            }
            unavailableObserved = lookup.status() == HeadLookupStatus.UNAVAILABLE;
            log.warn("Primary node '{}' could not resolve HEAD metadata", primaryNode);
        }

        for (String node : candidateNodes) {
            if (node.equals(primaryNode)) {
                continue;
            }
            HeadLookupResult lookup = tryHeadObjectFromNode(
                    node, objectPath, filePath, fileHash, parsedPath.tenantId());
            if (lookup.status() == HeadLookupStatus.FOUND) {
                return Result.success(lookup.head());
            }
            if (lookup.status() == HeadLookupStatus.UNAVAILABLE) {
                unavailableObserved = true;
            }
        }

        if (unavailableObserved) {
            log.warn("{} candidate nodes unavailable for headObject", candidateNodes.size());
            return Result.error(ResultEnum.FILE_SERVICE_ERROR,
                    StorageObjectHeadVO.missing(filePath, fileHash, parsedPath.tenantId()));
        }

        log.warn("Object missing across {} candidate nodes", candidateNodes.size());
        return Result.success(StorageObjectHeadVO.missing(filePath, fileHash, parsedPath.tenantId()));
    }

    /** Prepends any legacy node name parsed from historical chunk paths into a deduplicated node set. */
    static void addLegacyNodeFirst(LinkedHashSet<String> nodes, TenantContextUtil.ParsedChunkPath parsedPath) {
        if (parsedPath != null
                && parsedPath.legacyNodeName() != null
                && !parsedPath.legacyNodeName().isBlank()) {
            nodes.add(parsedPath.legacyNodeName());
        }
    }

    private Optional<byte[]> getFileByHashInternal(String filePath, String fileHash) {
        TenantContextUtil.ParsedChunkPath parsedPath = TenantContextUtil.parseChunkPath(filePath);
        if (parsedPath == null || !fileHash.equals(parsedPath.objectName())) {
            log.error("Invalid or mismatched chunk path '{}' for hash '{}'", filePath, fileHash);
            return Optional.empty();
        }

        List<String> candidateNodes = getReadCandidateNodes(fileHash, parsedPath);
        if (candidateNodes.isEmpty()) {
            log.error("No candidate nodes available for file '{}'", fileHash);
            return Optional.empty();
        }

        String objectPath = parsedPath.objectPath();
        String primaryNode = faultDomainManager.selectBestNodeForRead(candidateNodes);
        if (primaryNode != null) {
            Optional<byte[]> fileOpt = tryGetObjectFromNode(primaryNode, objectPath);
            if (fileOpt.isPresent()) {
                return fileOpt;
            }
            log.warn("Failed to read object '{}' from primary node '{}'", objectPath, primaryNode);
        }

        for (String node : candidateNodes) {
            if (node.equals(primaryNode) || !s3Monitor.isNodeOnline(node)) {
                continue;
            }
            Optional<byte[]> fileOpt = tryGetObjectFromNode(node, objectPath);
            if (fileOpt.isPresent()) {
                return fileOpt;
            }
        }

        log.error("Failed to retrieve object '{}' from any candidate node {}", objectPath, candidateNodes);
        return Optional.empty();
    }

    private Optional<String> getPresignedUrlInternal(String filePath, String fileHash) {
        TenantContextUtil.ParsedChunkPath parsedPath = TenantContextUtil.parseChunkPath(filePath);
        if (parsedPath == null || !fileHash.equals(parsedPath.objectName())) {
            log.error("Invalid or mismatched chunk path '{}' for hash '{}'", filePath, fileHash);
            return Optional.empty();
        }

        List<String> candidateNodes = getReadCandidateNodes(fileHash, parsedPath);
        if (candidateNodes.isEmpty()) {
            log.error("No candidate nodes available for file '{}'", fileHash);
            return Optional.empty();
        }

        String objectPath = parsedPath.objectPath();
        String primaryNode = faultDomainManager.selectBestNodeForRead(candidateNodes);
        if (primaryNode != null) {
            Optional<String> urlOpt = tryGetPresignedUrlFromNode(primaryNode, objectPath);
            if (urlOpt.isPresent()) {
                return urlOpt;
            }
            log.warn("Failed to presign object '{}' on primary node '{}'", objectPath, primaryNode);
        }

        for (String node : candidateNodes) {
            if (node.equals(primaryNode) || !s3Monitor.isNodeOnline(node)) {
                continue;
            }
            Optional<String> urlOpt = tryGetPresignedUrlFromNode(node, objectPath);
            if (urlOpt.isPresent()) {
                return urlOpt;
            }
        }

        log.error("Failed to presign object '{}' on any candidate node {}", objectPath, candidateNodes);
        return Optional.empty();
    }

    private List<String> getReadCandidateNodes(String fileHash, TenantContextUtil.ParsedChunkPath parsedPath) {
        LinkedHashSet<String> nodes = new LinkedHashSet<>();
        addLegacyNodeFirst(nodes, parsedPath);
        nodes.addAll(faultDomainManager.getCandidateNodes(fileHash));
        return new ArrayList<>(nodes);
    }

    private Optional<byte[]> tryGetObjectFromNode(String nodeName, String objectName) {
        if (!s3Monitor.isNodeOnline(nodeName)) {
            log.debug("Skipping offline node '{}' when reading '{}'", nodeName, objectName);
            return Optional.empty();
        }
        S3Client client = clientManager.getClient(nodeName);
        if (client == null) {
            log.debug("Skipping node '{}' with unavailable S3Client when reading '{}'", nodeName, objectName);
            return Optional.empty();
        }

        try {
            HeadObjectResponse headResponse = client.headObject(HeadObjectRequest.builder()
                    .bucket(nodeName)
                    .key(objectName)
                    .build());
            long objectSize = headResponse.contentLength();

            if (objectSize > MAX_IN_MEMORY_FILE_SIZE) {
                log.error("Object '{}' size ({} bytes) exceeds in-memory limit ({} bytes)",
                        objectName, objectSize, MAX_IN_MEMORY_FILE_SIZE);
                throw new RuntimeException("Object exceeds maximum in-memory size limit");
            }

            GetObjectRequest getRequest = GetObjectRequest.builder()
                    .bucket(nodeName)
                    .key(objectName)
                    .build();

            try (ResponseInputStream<GetObjectResponse> responseStream = client.getObject(getRequest);
                 ByteArrayOutputStream outputStream = new ByteArrayOutputStream((int) objectSize)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int bytesRead;
                long totalRead = 0;
                while ((bytesRead = responseStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                    totalRead += bytesRead;
                    if (totalRead > MAX_IN_MEMORY_FILE_SIZE) {
                        throw new RuntimeException("Object exceeded maximum in-memory size while streaming");
                    }
                }
                return Optional.of(outputStream.toByteArray());
            }
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            log.error("S3 error reading '{}' from node '{}': {}", objectName, nodeName, e.getMessage(), e);
            return Optional.empty();
        } catch (Exception e) {
            log.error("Unexpected error reading '{}' from node '{}': {}", objectName, nodeName, e.getMessage(), e);
            return Optional.empty();
        }
    }

    private Optional<String> tryGetPresignedUrlFromNode(String nodeName, String objectName) {
        if (!s3Monitor.isNodeOnline(nodeName)) {
            log.debug("Skipping offline node '{}' when presigning '{}'", nodeName, objectName);
            return Optional.empty();
        }
        S3Client client = clientManager.getClient(nodeName);
        if (client == null) {
            log.debug("Skipping node '{}' with unavailable S3Client when presigning '{}'", nodeName, objectName);
            return Optional.empty();
        }

        try {
            try {
                client.headObject(HeadObjectRequest.builder()
                        .bucket(nodeName)
                        .key(objectName)
                        .build());
            } catch (NoSuchKeyException e) {
                return Optional.empty();
            }

            S3Presigner presigner = clientManager.getPresigner(nodeName);
            if (presigner == null) {
                return Optional.empty();
            }

            GetObjectRequest getObjectRequest = GetObjectRequest.builder()
                    .bucket(nodeName)
                    .key(objectName)
                    .build();
            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(Duration.ofHours(EXPIRY_HOURS))
                    .getObjectRequest(getObjectRequest)
                    .build();
            PresignedGetObjectRequest presignedRequest = presigner.presignGetObject(presignRequest);
            return Optional.of(presignedRequest.url().toString());
        } catch (Exception e) {
            log.error("Failed to presign '{}' on node '{}': {}", objectName, nodeName, e.getMessage(), e);
            return Optional.empty();
        }
    }

    private HeadLookupResult tryHeadObjectFromNode(
            String nodeName,
            String objectName,
            String filePath,
            String fileHash,
            Long tenantId
    ) {
        if (!s3Monitor.isNodeOnline(nodeName)) {
            return new HeadLookupResult(HeadLookupStatus.UNAVAILABLE, null);
        }
        S3Client client = clientManager.getClient(nodeName);
        if (client == null) {
            return new HeadLookupResult(HeadLookupStatus.UNAVAILABLE, null);
        }

        try {
            HeadObjectResponse headResponse = client.headObject(HeadObjectRequest.builder()
                    .bucket(nodeName)
                    .key(objectName)
                    .build());
            Map<String, String> metadata = headResponse.metadata() != null ? headResponse.metadata() : Map.of();
            StorageObjectHeadVO head = new StorageObjectHeadVO(
                    true,
                    filePath,
                    fileHash,
                    tenantId,
                    parseLongMetadata(metadata.get(METADATA_TENANT_ID)),
                    nodeName,
                    headResponse.contentLength(),
                    headResponse.eTag(),
                    firstPresentMetadata(metadata, METADATA_FILE_HASH, "fileHash", "filehash", "sha256", "hash")
            );
            return new HeadLookupResult(HeadLookupStatus.FOUND, head);
        } catch (NoSuchKeyException e) {
            return new HeadLookupResult(HeadLookupStatus.MISSING, null);
        } catch (S3Exception e) {
            if (isMissingObject(e)) {
                return new HeadLookupResult(HeadLookupStatus.MISSING, null);
            }
            String errorCode = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : "";
            log.warn("S3 error inspecting HEAD for '{}' on node '{}' (status={}, code={}): {}",
                    objectName, nodeName, e.statusCode(), errorCode, e.getMessage());
            return new HeadLookupResult(HeadLookupStatus.UNAVAILABLE, null);
        } catch (Exception e) {
            log.error("Unexpected error reading HEAD for '{}' on node '{}': {}",
                    objectName, nodeName, e.getMessage(), e);
            return new HeadLookupResult(HeadLookupStatus.UNAVAILABLE, null);
        }
    }

    private boolean isMissingObject(S3Exception e) {
        String errorCode = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : "";
        return e.statusCode() == 404 || "NoSuchKey".equalsIgnoreCase(errorCode);
    }

    private String firstPresentMetadata(Map<String, String> metadata, String... keys) {
        for (String key : keys) {
            String value = metadata.get(key);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private Long parseLongMetadata(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            log.warn("Failed to parse tenant ID from object metadata: {}", value);
            return null;
        }
    }

    private enum HeadLookupStatus {
        FOUND,
        MISSING,
        UNAVAILABLE
    }

    private record HeadLookupResult(HeadLookupStatus status, StorageObjectHeadVO head) {
    }
}
