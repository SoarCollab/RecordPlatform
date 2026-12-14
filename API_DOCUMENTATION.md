# RecordPlatform API Documentation

> Comprehensive REST API documentation for the RecordPlatform backend services.

## Table of Contents

- [Overview](#overview)
- [Authentication](#authentication)
- [Response Format](#response-format)
- [Error Codes](#error-codes)
- [API Modules](#api-modules)
  - [Auth Module](#1-auth-module)
  - [User Module](#2-user-module)
  - [File Upload Module](#3-file-upload-module)
  - [File Operations Module](#4-file-operations-module)
  - [Image Module](#5-image-module)
  - [Conversation Module](#6-conversation-module)
  - [Message Module](#7-message-module)
  - [Announcement Module](#8-announcement-module)
  - [Ticket Module](#9-ticket-module)
  - [Permission Module](#10-permission-module-admin)
  - [Audit Module](#11-audit-module-admin)
  - [SSE Module](#12-sse-module)
  - [File Admin Module](#13-file-admin-module-admin)
  - [System Monitor Module](#14-system-monitor-module-admin)
  - [Friend Module](#15-friend-module)
  - [Friend File Share Module](#16-friend-file-share-module)
  - [Quota Module](#17-quota-module)
  - [Integrity Alerts Module](#18-integrity-alerts-module-admin)
  - [Attestation Batch Production Module](#19-attestation-batch-production-module-admin)
  - [Manifest Backfill Governance Module](#20-manifest-backfill-governance-module-admin)
  - [Controller-Aligned Endpoint Checklist](#21-controller-aligned-endpoint-checklist)
  - [Platform Control Plane](#22-platform-control-plane)
- [Appendix](#appendix)

---

## Overview

### Base Information

| Property     | Value                                   |
| ------------ | --------------------------------------- |
| Base URL     | `http://localhost:8000/record-platform` |
| API Version  | v1                                      |
| API Prefix   | `/api/v1/`                              |
| Content-Type | `application/json`                      |

### Service Architecture

- **User Authentication Service**: Registration, login, password management
- **File Storage Service**: File upload/download/sharing (blockchain certification + distributed storage)
- **Messaging Service**: Private messages, conversations, SSE push notifications
- **System Management Service**: Audit logs, permissions, announcements, tickets

---

## Authentication

### Authentication Method

All protected endpoints require a **Bearer Token** in the `Authorization` header.

```
Authorization: Bearer <your_jwt_token>
```

### Obtaining a Token

Call the login endpoint to obtain a JWT token:

```
POST /api/v1/auth/login
```

### Public Endpoints (No Auth Required)

- `POST /api/v1/auth/login` - User login (handled by Spring Security filter chain)
- `POST /api/v1/auth/verification-codes` - Request verification code
- `POST /api/v1/auth/register` - User registration
- `POST /api/v1/auth/password-resets/confirm` - Confirm password reset
- `PUT /api/v1/auth/password-resets` - Reset password
- `GET /api/v1/shares/{shareCode}/files` - Get shared files by code
- `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/chunks` - Public share download
- `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/decrypt-info` - Public share decrypt metadata
- `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/download-metadata` - Public manifest-backed download metadata
- `GET /api/v1/images/download/images/**` - Download images
- `GET /api/v1/shares/{shareCode}/info` - Get share basic info (public)
- `GET /api/v1/public/proofs/{proofId}/status` - Resolve current signed-proof status
- `GET /api/v1/public/proof-keys/{keyId}/versions/{keyVersion}` - Resolve a versioned proof verification key
- `GET /api/v1/sse/connect?token=...&x-tenant-id=...` - SSE connect entry (short-lived token required; tenant value is an untrusted Redis namespace hint)

The anonymous public-share allowlist is exactly `GET /api/v1/shares/{shareCode}/info`, `GET /api/v1/shares/{shareCode}/files`, `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/chunks`, `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/decrypt-info`, and `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/download-metadata`. No other share route is public by implication. These five routes require neither JWT nor `X-Tenant-ID`; a supplied tenant header is ignored. Share writes, saving shared files, and the authenticated share download/decrypt/metadata routes still require a Bearer token.

`POST /api/v1/auth/logout` is also handled by Spring Security (non-controller endpoint) and requires authenticated context.

---

## Response Format

All API responses use a unified `Result<T>` wrapper:

```json
{
  "code": 200,
  "message": "Operation successful",
  "data": { ... }
}
```

| Field     | Type    | Description                    |
| --------- | ------- | ------------------------------ |
| `code`    | Integer | Status code (200 = success)    |
| `message` | String  | Human-readable message         |
| `data`    | T       | Response payload (can be null) |

Business errors keep `HTTP 200` and are distinguished by `Result.code`.

### Success Response Example

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "username": "john",
    "role": "user",
    "token": "eyJhbGciOiJIUzI1NiIs...",
    "expire": "2025-01-17T12:00:00.000Z"
  }
}
```

### Error Response Example

```json
{
  "code": 20002,
  "message": "账号不存在或密码错误",
  "data": {
    "traceId": "9f3a2e63f8ac4cdb",
    "detail": "账号不存在或密码错误",
    "retryable": false,
    "retryAfterSeconds": null
  }
}
```

---

## Error Codes

### General Status Codes

| Code | Name    | Description           |
| ---- | ------- | --------------------- |
| 200  | SUCCESS | Operation successful  |
| 500  | FAIL    | Internal server error |

### Parameter Errors (10000-19999)

| Code  | Name                  | Description            |
| ----- | --------------------- | ---------------------- |
| 10000 | PARAM_ERROR           | Parameter error        |
| 10001 | PARAM_IS_INVALID      | Invalid parameter      |
| 10002 | PARAM_IS_BLANK        | Parameter is blank     |
| 10003 | PARAM_TYPE_BIND_ERROR | Parameter format error |
| 10004 | PARAM_NOT_COMPLETE    | Missing parameter      |
| 10005 | JSON_PARSE_ERROR      | JSON parsing failed    |

### User/Auth Errors (20000-29999)

| Code  | Name                   | Description                                    |
| ----- | ---------------------- | ---------------------------------------------- |
| 20001 | USER_NOT_LOGGED_IN     | User not logged in                             |
| 20002 | USER_LOGIN_ERROR       | Invalid username or password                   |
| 20003 | USER_ACCOUNT_FORBIDDEN | Account disabled                               |
| 20004 | USER_NOT_EXIST         | User does not exist                            |
| 20005 | USER_HAS_EXISTED       | User already exists                            |
| 20006 | USER_ACCOUNT_LOCKED    | Account locked due to too many failed attempts |

### External Service Errors (30000-39999)

| Code  | Name                          | Description                                                      |
| ----- | ----------------------------- | ---------------------------------------------------------------- |
| 30001 | CONTRACT_ERROR                | Smart contract call failed                                       |
| 30002 | INVALID_RETURN_VALUE          | Invalid contract return value                                    |
| 30003 | GET_USER_FILE_ERROR           | Failed to get user file                                          |
| 30004 | DELETE_USER_FILE_ERROR        | Failed to delete user file                                       |
| 30005 | GET_USER_SHARE_FILE_ERROR     | Failed to get shared file                                        |
| 30006 | BLOCKCHAIN_ERROR              | Blockchain service request failed                                |
| 30007 | TRANSACTION_NOT_FOUND         | Transaction record not found                                     |
| 30008 | TRANSACTION_RECEIPT_NOT_FOUND | Transaction receipt not found                                    |
| 30009 | FILE_SERVICE_ERROR            | File service request failed                                      |
| 30010 | SERVICE_CIRCUIT_OPEN          | Service temporarily unavailable (circuit breaker)                |
| 30011 | SERVICE_TIMEOUT               | Service response timeout                                         |
| 30012 | BLOCKCHAIN_TIMEOUT            | Blockchain service response timeout                              |
| 30013 | BLOCKCHAIN_UNREACHABLE        | Blockchain node connection failed                                |
| 30014 | STORAGE_QUORUM_NOT_REACHED    | Storage write quorum not reached                                 |
| 30015 | STORAGE_INSUFFICIENT_REPLICAS | Insufficient storage nodes available                             |
| 30016 | STORAGE_DEGRADED_WRITE        | Storage wrote in degraded mode, will sync when nodes recover     |

### System Errors (40000-49999)

| Code  | Name                     | Description                          |
| ----- | ------------------------ | ------------------------------------ |
| 40001 | FILE_MAX_SIZE_OVERFLOW   | File size exceeds limit              |
| 40002 | FILE_ACCEPT_NOT_SUPPORT  | File format not supported            |
| 40003 | SYSTEM_BUSY              | System busy                          |
| 40004 | RATE_LIMIT_EXCEEDED      | Rate limit exceeded                  |
| 40005 | SERVICE_UNAVAILABLE      | Service temporarily unavailable      |
| 40006 | UPLOAD_SESSION_NOT_FOUND | Upload session not found or expired  |

### Data Errors (50000-59999)

| Code  | Name                | Description             |
| ----- | ------------------- | ----------------------- |
| 50001 | RESULT_DATA_NONE    | Data not found          |
| 50002 | DATA_IS_WRONG       | Data error              |
| 50003 | DATA_ALREADY_EXISTED| Data already exists     |
| 50004 | AUTH_CODE_ERROR     | Verification code error |
| 50005 | FILE_UPLOAD_ERROR   | File upload failed      |
| 50006 | FILE_DOWNLOAD_ERROR | File download failed    |
| 50007 | FILE_DELETE_ERROR   | File delete failed      |
| 50008 | FILE_NOT_EXIST      | File does not exist     |
| 50009 | FILE_EMPTY          | File is empty           |
| 50010 | FILE_RECORD_ERROR   | File attestation failed |
| 50011 | SHARE_CANCELLED     | Share link has been cancelled |
| 50012 | SHARE_EXPIRED       | Share has expired       |
| 50013 | QUOTA_EXCEEDED      | Storage quota exceeded  |

### Message Service Errors (60000-69999)

| Code  | Name                      | Description                          |
| ----- | ------------------------- | ------------------------------------ |
| 60001 | MESSAGE_NOT_FOUND         | Message not found                    |
| 60002 | CONVERSATION_NOT_FOUND    | Conversation not found               |
| 60003 | CANNOT_MESSAGE_SELF       | Cannot send message to yourself      |
| 60004 | ANNOUNCEMENT_NOT_FOUND    | Announcement not found               |
| 60005 | TICKET_NOT_FOUND          | Ticket not found                     |
| 60006 | TICKET_ALREADY_CLOSED     | Ticket already closed                |
| 60007 | TICKET_NOT_OWNER          | No permission to operate this ticket |
| 60008 | INVALID_TICKET_STATUS     | Invalid ticket status                |
| 60009 | ATTACHMENT_LIMIT_EXCEEDED | Attachment count exceeds limit       |

### Friend System Errors (60010-60019)

| Code  | Name                       | Description                               |
| ----- | -------------------------- | ----------------------------------------- |
| 60010 | NOT_FRIENDS                | Not friends, cannot send message          |
| 60011 | FRIEND_REQUEST_EXISTS      | Friend request already sent               |
| 60012 | ALREADY_FRIENDS            | Already friends                           |
| 60013 | CANNOT_ADD_SELF            | Cannot add yourself as friend             |
| 60014 | FRIEND_REQUEST_NOT_FOUND   | Friend request not found                  |
| 60015 | FRIEND_REQUEST_PROCESSED   | Friend request already processed          |
| 60016 | FRIEND_SHARE_NOT_FOUND     | Friend share not found                    |
| 60017 | FRIEND_SHARE_UNAUTHORIZED  | No permission to operate friend share     |

### Permission Errors (70000-79999)

| Code  | Name                       | Description                |
| ----- | -------------------------- | -------------------------- |
| 70001 | PERMISSION_UNAUTHENTICATED | Authentication required    |
| 70002 | PERMISSION_UNAUTHORIZED    | Permission denied          |
| 70003 | PERMISSION_EXPIRE          | Login session expired       |
| 70004 | PERMISSION_TOKEN_EXPIRED   | Token expired              |
| 70005 | PERMISSION_LIMIT           | Access limit reached       |
| 70006 | PERMISSION_TOKEN_INVALID   | Invalid token              |
| 70007 | PERMISSION_SIGNATURE_ERROR | Signature verification failed |

---

## API Modules

---

## 1. Auth Module

Base Path: `/api/v1/auth` (login/logout handled by Spring Security filter chain, not directly declared in controllers)

### 1.1 Login

Authenticate user and obtain JWT token.

```
POST /api/v1/auth/login
```

> Spring Security managed endpoint (non-controller declaration).

**Authentication**: None

**Path Parameters**:

| Parameter | Type   | Required | Description |
| --------- | ------ | -------- | ----------- |
| username  | string | Yes      | Username    |
| password  | string | Yes      | Password    |

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "username": "john",
    "role": "user",
    "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
    "expire": "2025-01-17T12:00:00.000Z"
  }
}
```

**Response Fields (AuthorizeVO)**:

| Field    | Type   | Description                    |
| -------- | ------ | ------------------------------ |
| username | string | Username                       |
| role     | string | User role (user/admin/monitor) |
| token    | string | JWT token                      |
| expire   | Date   | Token expiration time          |

---

### 1.2 Logout

Invalidate current JWT token.

```
POST /api/v1/auth/logout
```

> Spring Security managed endpoint (non-controller declaration).

**Authentication**: Bearer Token

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": null
}
```

---

### 1.3 Request Verification Code

Send verification code to email.

```
POST /api/v1/auth/verification-codes
```

**Authentication**: None

**Query Parameters**:

| Parameter | Type   | Required | Description                                 |
| --------- | ------ | -------- | ------------------------------------------- |
| email     | string | Yes      | Email address (must be valid email format)  |
| type      | string | Yes      | Code type: `register`, `reset`, or `modify` |

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": null
}
```

---

### 1.4 Register

Register a new user account.

```
POST /api/v1/auth/register
```

**Authentication**: None

**Request Body (EmailRegisterVO)**:

```json
{
  "email": "user@example.com",
  "code": "123456",
  "username": "john",
  "password": "mypassword123"
}
```

| Field    | Type   | Required | Validation                         |
| -------- | ------ | -------- | ---------------------------------- |
| email    | string | Yes      | Valid email format                 |
| code     | string | Yes      | Exactly 6 characters               |
| username | string | Yes      | 1-10 chars, alphanumeric + Chinese |
| password | string | Yes      | 6-20 characters                    |

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": null
}
```

---

### 1.5 Confirm Password Reset

Verify email and code before resetting password.

```
POST /api/v1/auth/password-resets/confirm
```

**Authentication**: None

**Request Body (ConfirmResetVO)**:

```json
{
  "email": "user@example.com",
  "code": "123456"
}
```

---

### 1.6 Reset Password

Reset user password with verification code.

```
PUT /api/v1/auth/password-resets
```

**Authentication**: None

**Request Body (EmailResetVO)**:

```json
{
  "email": "user@example.com",
  "code": "123456",
  "password": "newpassword123"
}
```

---

### 1.7 Refresh Access Token

Refresh the JWT access token.

```
POST /api/v1/auth/tokens/refresh
```

**Authentication**: Bearer Token

**Response (RefreshTokenVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "token": "eyJhbGciOiJIUzI1NiIs...",
    "expire": "2025-01-17T14:00:00.000Z"
  }
}
```

---

### 1.8 Get SSE Token

Obtain a short-lived token for SSE connection.

```
POST /api/v1/auth/tokens/sse
```

**Authentication**: Bearer Token

**Response (SseTokenVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "token": "sse-short-lived-token-xxx",
    "ttl": 30
  }
}
```

| Field | Type   | Description                       |
| ----- | ------ | --------------------------------- |
| token | string | Short-lived SSE connection token  |
| ttl   | int    | Token time-to-live in seconds     |

---

## 2. User Module

Base Path: `/api/v1/users`

### 2.1 Get User Info

Get current user's profile information.

```
GET /api/v1/users/info
```

**Authentication**: Bearer Token

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "externalId": "abc123xyz",
    "username": "john",
    "email": "user@example.com",
    "role": "user",
    "avatar": "/api/v1/images/download/images/avatar/xxx.jpg",
    "registerTime": "2025-01-01T00:00:00.000Z"
  }
}
```

**Response Fields (AccountVO)**:

| Field        | Type   | Description                    |
| ------------ | ------ | ------------------------------ |
| externalId   | string | External user ID (for API use) |
| username     | string | Username                       |
| email        | string | Email address                  |
| role         | string | User role                      |
| avatar       | string | Avatar URL                     |
| registerTime | Date   | Registration time              |

---

### 2.2 Modify Email

Change user's email address.

```
PUT /api/v1/users/email
```

**Authentication**: Bearer Token

**Request Body (ModifyEmailVO)**:

```json
{
  "email": "newemail@example.com",
  "code": "123456"
}
```

---

### 2.3 Change Password

Change user's password.

```
PUT /api/v1/users/password
```

**Authentication**: Bearer Token

**Request Body (ChangePasswordVO)**:

```json
{
  "password": "oldpassword",
  "new_password": "newpassword123"
}
```

---

## 3. File Upload Module

Base Path: `/api/v1/upload-sessions`

This module exposes two upload paths:

- Backend-proxied chunk upload with pause/resume support.
- Direct multipart upload where the frontend uploads chunk bytes to object storage through presigned URLs and the backend only validates metadata, registers the file, persists the chunk manifest, and records attestation.

Clients should first read `GET /api/v1/upload-sessions/policy`. The response is the authoritative list of allowed filename extensions, compatible MIME aliases, preview modes, capability groups, and the maximum file size. Empty MIME values and `application/octet-stream` fall back to the extension; concrete MIME values must match the extension.

### Upload Flow

1. Call `POST /api/v1/upload-sessions` to initialize upload session
2. Upload each chunk via `PUT /api/v1/upload-sessions/{clientId}/chunks/{chunkNumber}`
3. Monitor progress via `GET /api/v1/upload-sessions/{clientId}/progress`
4. Call `POST /api/v1/upload-sessions/{clientId}/complete` when all chunks uploaded
5. Optionally use `pause` and `resume` endpoints for interruption control

Direct multipart flow:

1. Call `POST /api/v1/upload-sessions/direct` with declared chunk metadata.
2. Upload every chunk to the returned `uploadUrl`.
3. Call `POST /api/v1/upload-sessions/{clientId}/direct/complete` with each object-storage ETag.
4. Abort an unfinished direct session with `DELETE /api/v1/upload-sessions/{clientId}/direct`.

Direct uploads currently represent unencrypted object-storage bytes: every part must declare the same `plainHash` and `cipherHash`, and the persisted `fileParam.encryptionAlgorithm` is `NONE`.

---

### 3.1 Start Upload

Initialize a new upload session.

```
POST /api/v1/upload-sessions
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter   | Type   | Required | Description                                                   |
| ----------- | ------ | -------- | ------------------------------------------------------------- |
| fileName    | string | Yes      | File name                                                     |
| fileSize    | long   | Yes      | File size in bytes                                            |
| contentType | string | No       | MIME type; empty browser values fall back to the extension    |
| clientId    | string | No       | Client-provided ID (optional, auto-generated if not provided) |
| chunkSize   | int    | Yes      | Size of each chunk                                            |
| totalChunks | int    | Yes      | Total number of chunks                                        |

**Response (StartUploadVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "clientId": "abc123",
    "chunkSize": 5242880,
    "totalChunks": 10,
    "singleChunk": false,
    "processedChunks": [],
    "resumed": false
  }
}
```

---

### 3.2 Upload Chunk

Upload a single file chunk.

```
PUT /api/v1/upload-sessions/{clientId}/chunks/{chunkNumber}
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter   | Type   | Required | Description           |
| ----------- | ------ | -------- | --------------------- |
| clientId    | string | Yes      | Upload session ID     |
| chunkNumber | int    | Yes      | Chunk index (0-based) |

**Form Data**:

| Parameter | Type          | Required | Description     |
| --------- | ------------- | -------- | --------------- |
| file      | MultipartFile | Yes      | Chunk file data |

**Response**:

```json
{
  "code": 200,
  "message": "分片上传成功",
  "data": null
}
```

---

### 3.3 Complete Upload

Finalize the upload and trigger file processing.

```
POST /api/v1/upload-sessions/{clientId}/complete
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter | Type   | Required | Description       |
| --------- | ------ | -------- | ----------------- |
| clientId  | string | Yes      | Upload session ID |

---

### 3.4 Pause Upload

Pause an ongoing upload.

```
POST /api/v1/upload-sessions/{clientId}/pause
```

**Path Parameters**:

| Parameter | Type   | Required | Description       |
| --------- | ------ | -------- | ----------------- |
| clientId  | string | Yes      | Upload session ID |

---

### 3.5 Resume Upload

Resume a paused upload.

```
POST /api/v1/upload-sessions/{clientId}/resume
```

**Response (ResumeUploadVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "processedChunks": [0, 1, 2, 3],
    "totalChunks": 10
  }
}
```

---

### 3.6 Cancel Upload

Cancel and clean up an upload session.

```
DELETE /api/v1/upload-sessions/{clientId}
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter | Type   | Required | Description       |
| --------- | ------ | -------- | ----------------- |
| clientId  | string | Yes      | Upload session ID |

---

### 3.7 Check Upload Status

Get current upload status.

```
GET /api/v1/upload-sessions/{clientId}
```

**Path Parameters**:

| Parameter | Type   | Required | Description       |
| --------- | ------ | -------- | ----------------- |
| clientId  | string | Yes      | Upload session ID |

**Response (FileUploadStatusVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "fileName": "document.pdf",
    "fileSize": 52428800,
    "clientId": "abc123",
    "paused": false,
    "status": "UPLOADING",
    "progress": 40,
    "processedChunks": [0, 1, 2, 3],
    "processedChunkCount": 4,
    "totalChunks": 10
  }
}
```

**Status Values**: `UPLOADING`, `PAUSED`, `PROCESSING_COMPLETE`, `NOT_FOUND`

---

### 3.8 Get Upload Progress

Get detailed upload progress.

```
GET /api/v1/upload-sessions/{clientId}/progress
```

**Response (ProgressVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "progress": 40,
    "uploadProgress": 50,
    "processProgress": 30,
    "uploadedChunkCount": 5,
    "processedChunkCount": 3,
    "totalChunks": 10,
    "clientId": "abc123"
  }
}
```

---

### 3.9 Create Direct Multipart Upload

Create a direct multipart upload session and return presigned object-storage upload URLs.

```
POST /api/v1/upload-sessions/direct
```

**Authentication**: Bearer Token

**Request Body (DirectUploadSessionRequest)**:

```json
{
  "fileName": "report.pdf",
  "fileSize": 2048,
  "contentType": "application/pdf",
  "clientId": "optional-client-id",
  "chunkSize": 1024,
  "totalChunks": 2,
  "fileId": null,
  "parts": [
    {
      "index": 0,
      "size": 1024,
      "plainHash": "sha256:plain-0",
      "cipherHash": "sha256:plain-0",
      "checksumAlgorithm": "SHA-256"
    }
  ]
}
```

`parts` must be contiguous from index `0`, sizes must match the declared `fileSize` and `chunkSize`, and `cipherHash` must equal `plainHash` for the current `encryptionAlgorithm=NONE` direct-upload contract.

**Response (DirectUploadSessionVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "clientId": "abc123",
    "chunkSize": 1024,
    "totalChunks": 2,
    "resumed": false,
    "manifestSchemaId": "cn.flying.chunk-manifest.v1",
    "parts": [
      {
        "index": 0,
        "size": 1024,
        "uploadUrl": "https://storage.example.com/staging/abc123/0?signature=...",
        "expiresAtEpochSeconds": 1782806400,
        "storagePath": "storage/tenant/1/chunk/sha256:plain-0",
        "plainHash": "sha256:plain-0",
        "cipherHash": "sha256:plain-0"
      }
    ]
  }
}
```

---

### 3.10 Complete Direct Multipart Upload

Validate uploaded staging objects, write final replicated chunks, register the file, persist the active chunk manifest, and write the file attestation.

```
POST /api/v1/upload-sessions/{clientId}/direct/complete
```

**Authentication**: Bearer Token

**Request Body (DirectUploadCompleteRequest)**:

```json
{
  "parts": [
    {
      "index": 0,
      "eTag": "\"object-etag\""
    }
  ]
}
```

The backend re-reads staging objects, verifies the object SHA-256 against the declared `cipherHash`, and rejects completion when any part is missing or mismatched.

**Response (DirectUploadCompleteVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "clientId": "abc123",
    "fileId": "9P6q...",
    "fileHash": "sha256:file",
    "transactionHash": "0xabc...",
    "manifestHash": "sha256:manifest",
    "status": "SUCCESS"
  }
}
```

---

### 3.11 Abort Direct Multipart Upload

Abort an unfinished direct multipart upload and delete staging objects on a best-effort basis.

```
DELETE /api/v1/upload-sessions/{clientId}/direct
```

**Authentication**: Bearer Token

---

## 4. File Operations Module

Base Path: `/api/v1/files`

### 4.1 Get User Files (List)

Get all user files (metadata only).

```
GET /api/v1/files
```

**Authentication**: Bearer Token

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": [
    {
      "id": "123",
      "fileName": "document.pdf",
      "classification": "document",
      "fileParam": "{\"type\":\"pdf\",\"size\":1024}",
      "fileHash": "abc123hash",
      "transactionHash": "0x123...",
      "status": 1,
      "createTime": "2025-01-01T00:00:00.000Z"
    }
  ]
}
```

---

### 4.2 Get User Files (Paginated)

Get user files with pagination.

```
GET /api/v1/files
```

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 10) |

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "records": [...],
    "total": 100,
    "size": 10,
    "current": 1,
    "pages": 10
  }
}
```

---

### 4.3 Delete Files

Delete files by their hash values or IDs.

```
DELETE /api/v1/files
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter   | Type     | Required | Description                               |
| ----------- | -------- | -------- | ----------------------------------------- |
| identifiers | string[] | Yes      | List of file hashes or file IDs to delete |

---

### 4.4 Delete File by ID (Admin)

Delete a file by its ID (admin only).

```
DELETE /api/v1/files/{id}
```

**Authentication**: Bearer Token + `file:admin` permission

**Path Parameters**:

| Parameter | Type   | Required | Description        |
| --------- | ------ | -------- | ------------------ |
| id        | string | Yes      | File ID to delete  |

---

### 4.5 Get File Download Metadata

Get authorized pre-signed chunk download metadata for the normal owned-file download path. The response is built from the active chunk manifest and includes ordered chunk URLs, hash metadata, algorithm metadata, and decrypt metadata resolved from the active key envelope when the file is encrypted.

`download-metadata` requires an active `cn.flying.chunk-manifest.v1` record. Files without an active manifest return `FILE_RECORD_ERROR` with a machine-readable `ManifestErrorDetail`; they do not silently fall back to URL-only download metadata.

```
GET /api/v1/files/hash/{fileHash}/download-metadata
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type   | Required | Description |
| --------- | ------ | -------- | ----------- |
| fileHash  | string | Yes      | File hash   |

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "fileId": "9P6q...",
    "fileHash": "chain-record-id",
    "fileName": "report.pdf",
    "fileSize": 2048,
    "contentType": "application/pdf",
    "initialKey": null,
    "keyGrant": null,
    "manifestSchemaId": "cn.flying.chunk-manifest.v1",
    "manifestHash": "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "canonicalManifestJson": "{\"schema\":\"cn.flying.chunk-manifest.v1\",...}",
    "manifestStatus": "ACTIVE",
    "manifestClassification": "ALREADY_MANIFEST",
    "manifestErrorCode": null,
    "legacyDownloadAllowed": false,
    "hashAlgorithm": "SHA-256",
    "encryptionAlgorithm": "NONE",
    "storageBackend": "S3",
    "chunkSize": 1024,
    "totalChunks": 2,
    "accessIdentity": {
      "accessKind": "OWNER",
      "identityHash": "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "fileVersion": 1,
      "manifestHash": "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
      "algorithmSuite": "NONE"
    },
    "parts": [
      {
        "index": 0,
        "size": 1024,
        "downloadUrl": "https://storage.example.com/chunk-0?signature=...",
        "expiresAtEpochSeconds": 1782806400,
        "storagePath": "chunks/0",
        "plainHash": "sha256:plain-0",
        "cipherHash": "sha256:cipher-0",
        "checksumAlgorithm": "SHA-256"
      }
    ]
  }
}
```

For encrypted files, the default `grant-v1` response keeps `initialKey` null and returns a short-lived `keyGrant`, which must be consumed through the matching authenticated or public grant-consume POST immediately before decryption. For unencrypted direct multipart uploads, both key fields are null and `encryptionAlgorithm` is `NONE`.

Encrypted clients send `X-Key-Delivery-Protocol: grant-v1` and a cryptographically random, memory-only `X-Download-Session-ID` on metadata/decrypt-info requests. Immediately before decryption, owner, friend-share, and authenticated-share clients call `POST /api/v1/files/key-grants/consume`; anonymous public-share clients call `POST /api/v1/public/key-grants/consume`. Both endpoints accept `{ "grantReference": "...", "sessionId": "..." }` in the JSON body. Grant references and session IDs must never appear in URLs, persistent browser state, access logs, WAF/APM payloads, or cross-tab messages.

Metadata, decrypt-info, and consume responses are `Cache-Control: no-store`. A grant is bound to the authorized actor/client, tenant/share, file version, algorithm suite, key envelope, and download session; rotation, revocation, supersede, version drift, or binding mismatch fails closed. The one allowed same-session retry covers a lost consume response/provider failure and does not authorize replay by a different caller. `plaintext-v0` is a server-disabled-by-default, explicitly negotiated, hard-deadline migration protocol; new clients must not request it or expect plaintext `initialKey`.

Owner, friend-share, authenticated-share, and public-share metadata use this same manifest contract. The share-code endpoints are `GET /api/v1/shares/{shareCode}/files/{fileHash}/download-metadata` (Bearer required) and `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/download-metadata` (anonymous). `accessIdentity` binds the server-authorized access kind, tenant/actor-or-client/share identity, file version, manifest hash, and algorithm suite without exposing those raw authorization fields. A client may refresh metadata once after a part returns 401/403 only when the complete stable identity and part evidence remain unchanged; a second expiry or any identity drift fails closed.

For an active manifest, `manifestStatus=ACTIVE`, `manifestClassification=ALREADY_MANIFEST`, `manifestErrorCode=null`, and `legacyDownloadAllowed=false`. `canonicalManifestJson` excludes secret key material and binds the ordered part contract.

The default missing-manifest error before an administrator classifies the record is:

```json
{
  "code": 50010,
  "message": "ManifestErrorDetail[manifestStatus=REUPLOAD_REQUIRED, manifestClassification=UNCLASSIFIED, manifestErrorCode=MISSING_MANIFEST_UNCLASSIFIED, legacyDownloadAllowed=false]",
  "data": {
    "traceId": "request-trace-id",
    "detail": {
      "manifestStatus": "REUPLOAD_REQUIRED",
      "manifestClassification": "UNCLASSIFIED",
      "manifestErrorCode": "MISSING_MANIFEST_UNCLASSIFIED",
      "legacyDownloadAllowed": false
    }
  }
}
```

The handler carries `ManifestErrorDetail` under the standard `ErrorPayload` at `data.detail`; `data.traceId` remains available for diagnostics. After governance classification, the four detail fields reflect the latest item. Clients must branch on `data.detail`, not the non-contractual `message` text. `legacyDownloadAllowed` is an explicit policy decision and must not be inferred from a missing row.

`GET /api/v1/files/hash/{fileHash}/addresses` remains available as a URL-only endpoint for clients that intentionally manage decrypt metadata separately. New owned-file downloads should use `download-metadata` as the primary contract.

---

### 4.6 Get Transaction Record

Get blockchain transaction details for a file.

```
GET /api/v1/transactions/{transactionHash}
```

**Query Parameters**:

| Parameter       | Type   | Required | Description                 |
| --------------- | ------ | -------- | --------------------------- |
| transactionHash | string | Yes      | Blockchain transaction hash |

**Response (TransactionVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "transactionHash": "0x123...",
    "blockNumber": 12345,
    "timestamp": "2025-01-01T00:00:00.000Z"
  }
}
```

---

### 4.7 Download File

Backend-proxied encrypted shard download. This endpoint returns backend-assembled `List<byte[]>` content and is intended for small-file or controlled operational paths. Normal large-file owned downloads should use `GET /api/v1/files/hash/{fileHash}/download-metadata`.

```
GET /api/v1/files/hash/{fileHash}/chunks
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type   | Required | Description |
| --------- | ------ | -------- | ----------- |
| fileHash  | string | Yes      | File hash   |

**Response**: `Result<List<byte[]>>` - List of encrypted file shards

---

### 4.8 Generate Sharing Code

Generate a sharing code for files.

```
POST /api/v1/shares
```

**Authentication**: Bearer Token

**Request Body (fileSharingVO)**:

```json
{
  "fileHash": ["hash1", "hash2"],
  "maxAccesses": 10
}
```

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": "SHARE-ABC123XYZ"
}
```

---

### 4.9 Get Shared Files

Get files by sharing code under the anonymous public-share tenant boundary.

```
GET /api/v1/shares/{shareCode}/files
```

**Authentication**: None

`X-Tenant-ID` is not an authorization or data-selection input on this route. The backend resolves the owner tenant from the matching `shareCode` metadata, limits cross-tenant access to that metadata lookup, and performs every applicable subsequent file, key-envelope, access-count, and share-access-audit operation inside the owner tenant.

**Path Parameters**:

| Parameter   | Type   | Required | Description  |
| ----------- | ------ | -------- | ------------ |
| shareCode   | string | Yes      | Sharing code |

#### Anonymous Public-Share Contract

| Method | Endpoint | Rate Limit |
| ------ | -------- | ---------- |
| GET | `/api/v1/shares/{shareCode}/info` | Not part of the 30/60 transfer bucket |
| GET | `/api/v1/shares/{shareCode}/files` | Not part of the 30/60 transfer bucket |
| GET | `/api/v1/public/shares/{shareCode}/files/{fileHash}/chunks` | Shared canonical-IP bucket, 30/60 seconds |
| GET | `/api/v1/public/shares/{shareCode}/files/{fileHash}/decrypt-info` | Shared canonical-IP bucket, 30/60 seconds |
| GET | `/api/v1/public/shares/{shareCode}/files/{fileHash}/download-metadata` | Shared canonical-IP bucket, 30/60 seconds |

All five routes ignore caller-supplied `X-Tenant-ID`, including `0`, another tenant, or malformed values. The server derives the owner tenant from `shareCode`; public/private, active/cancelled/expired, unknown type/status, and included-file checks remain fail closed. The current model has no share-password field; password-protected shares require a separate end-to-end feature. Anonymous `sys_operation_log` rows use system tenant `0`, while emitted `share_access_log` rows use the owner tenant. Both audit paths use the same canonical trusted-client IP used by public-share rate limiting.

The public chunk, decrypt-info, and download-metadata routes share `rate:limit:public:share-access:v2:ip:<canonical-ip>`. The key contains no tenant, JWT role, endpoint method, or raw forwarding-header value. Unless the direct peer matches the configured numeric trusted-proxy allowlist, `X-Forwarded-For` and `X-Real-IP` are ignored. The first 30 combined requests may enter the controller; the current 31st request remains HTTP 200 with business code `70005`.

---

### 4.10 Save Shared Files

Save shared files to current user's account.

```
POST /api/v1/shares/{shareCode}/files/save
```

**Request Body**:

```json
{
  "sharingFileIdList": ["fileId1", "fileId2"]
}
```

---

### 4.11 Additional Controller-Aligned Endpoints (Current Baseline)

The following REST endpoints are also active in current controllers/OpenAPI and should be treated as canonical:

| Method | Endpoint | Description |
| ------ | -------- | ----------- |
| GET | `/api/v1/files/{id}` | Get file detail by ID |
| GET | `/api/v1/files/{id}/proof-bundle` | Export verifier-ready proof bundle by file ID |
| GET | `/api/v1/files/attestation-leaves/{leafId}/proof-bundle` | Export verifier-ready proof bundle by attestation leaf ID |
| GET | `/api/v1/files/{id}/proof-bundle.zip` | Export a deterministic signed proof ZIP by file ID |
| GET | `/api/v1/files/attestation-leaves/{leafId}/proof-bundle.zip` | Export a deterministic signed proof ZIP by attestation leaf ID |
| POST | `/api/v1/files/attestation-leaves/{leafId}/proof-status/revoke` | Idempotently revoke an issued signed proof |
| GET | `/api/v1/files/stats` | Get user file statistics |
| GET | `/api/v1/files/shares` | Get current user's share list |
| DELETE | `/api/v1/files/share/{shareCode}` | Cancel share by code |
| GET | `/api/v1/files/{id}/provenance` | Get file provenance chain (admin) |
| GET | `/api/v1/tickets/unread-count` | Get unread ticket count |

> Quota endpoints are documented in [Section 17: Quota Module](#17-quota-module).
> Batch download metrics reporting is documented in [Section 4.12](#412-report-batch-download-metrics).

---

### 4.12 Report Batch Download Metrics

Report quality metrics for a batch download session. Metrics are written to Micrometer and do not affect the download flow — failures in reporting do not block the download.

```
POST /api/v1/files/download-batches/report
```

**Authentication**: Bearer Token

**Request Body (BatchDownloadMetricsReportVO)**:

```json
{
  "batchId": "batch-abc-123",
  "total": 5,
  "successCount": 4,
  "failedCount": 1,
  "retryCount": 2,
  "durationMs": 12500,
  "failureReasons": {
    "network": 1
  }
}
```

| Field          | Type                | Required | Description                                      |
| -------------- | ------------------- | -------- | ------------------------------------------------ |
| batchId        | string              | Yes      | Unique batch identifier                          |
| total          | int                 | Yes      | Total files in batch (1-100)                     |
| successCount   | int                 | Yes      | Successfully downloaded files (≥0)               |
| failedCount    | int                 | Yes      | Failed files (≥0, successCount + failedCount = total) |
| retryCount     | int                 | Yes      | Total retry attempts excluding first try (≥0)    |
| durationMs     | long                | Yes      | Total batch duration in milliseconds (≥0)        |
| failureReasons | map\<string, int\>  | No       | Failure reason distribution (reason → count). Reasons are normalized to: `quota`, `network`, `decrypt`, `cancelled`, `auth`, `other` |

**Validation Rules**:
- `successCount + failedCount` must equal `total`
- Sum of all `failureReasons` values must equal `failedCount`
- Each `failureReasons` count must be a positive integer

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": "ok"
}
```

> **Note**: This endpoint is fire-and-forget from the client perspective. Reporting failures should be silently ignored by the client to avoid blocking the download flow.

---

### 4.13 Export Proof Bundle

The canonical export is a deterministic, Ed25519-signed `record-platform-proof-manifest.v2` ZIP. The two `proof-bundle.v1.1` JSON routes remain available for compatibility but are deprecated and unsigned.

```
GET /api/v1/files/{id}/proof-bundle.zip
GET /api/v1/files/attestation-leaves/{leafId}/proof-bundle.zip

# Deprecated compatibility JSON
GET /api/v1/files/{id}/proof-bundle
GET /api/v1/files/attestation-leaves/{leafId}/proof-bundle
```

**Authentication**: Bearer Token

The signed export requires the current tenant and owner (or an authorized administrator). Before issuing or rebuilding a ZIP, the backend revalidates the successful file version, the persisted original-byte `contentHash`, its protected upload source record, the active chunk manifest, every storage HEAD record, the `MANIFEST_HASH` Merkle leaf/path/root, the completed batch receipt, and the immutable contract-registry snapshot. A missing historical `contentHash` is not backfilled from `chainRecordId`; the export fails closed.

The completed receipt accepts only `CHAIN_WRITE` with a valid 32-byte hexadecimal transaction hash, or `CHAIN_QUERY_BEFORE_WRITE` / `CHAIN_QUERY_AFTER_WRITE` with no transaction hash; in every case the 32-byte chain root must equal the persisted Merkle root. Both ZIP routes share one tenant/user rate-limit bucket: 10 requests per minute for regular users and 30 for administrator or monitor roles. One application instance validates at most eight proof exports concurrently, a proof manifest may contain at most 128 chunks, and storage HEAD validation has a 60-second overall budget. Capacity exhaustion and storage-budget expiry are retryable dependency failures and never mark an issuance `INVALID`.

The successful response is `application/zip` with a safe `record-proof-{fileId}-{version}.zip` attachment name, `Cache-Control: no-store, must-revalidate`, and `X-Proof-Manifest-Hash`. A saturated export bulkhead or expired storage deadline returns JSON `503 SERVICE_UNAVAILABLE` with `Retry-After: 5`; clients may retry without assuming the proof became invalid. The archive always contains exactly eight root-level STORED entries in this order:

1. `manifest.json`
2. `file.hash`
3. `chunk-manifest.json`
4. `merkle-proof.json`
5. `blockchain-receipt.json`
6. `issuer-signature.jws`
7. `verification-policy.json`
8. `README.verify.md`

Entry names, order, timestamp, CRC, canonical JSON, and byte encoding are fixed. Each entry is limited to 1 MiB and the logical payload total to 4 MiB. Additional, nested, absolute, or traversal entry names are rejected. `manifest.json` binds the six evidence entries by SHA-256 and byte length; `issuer-signature.jws` is compact JWS `EdDSA` whose decoded payload must equal the canonical manifest bytes exactly. The manifest and JWS are directly bound and therefore are not recursively listed as their own evidence entries.

`file.hash` is UTF-8 and `issuer-signature.jws` is ASCII; each contains exactly one trailing LF byte. The canonicalizer sorts every JSON object key alphabetically. The canonical JSON schemas and their complete record fields are:

| Schema | Required fields in the v2 record |
| ------ | -------------------------------- |
| `record-platform-proof-manifest.v2` | `schemaVersion`, `proofId`, `fileId`, `fileVersion`, `leafId`, `batchNo`, `issuedAt`, `issuedStatus`, `statusLocation`, `signature`, `entries` |
| `record-platform-proof-chunk-manifest.v2` | `schemaVersion`, `fileId`, `fileVersion`, `contentHash`, `chainRecordId`, `manifestHash`, `sourceSchema`, `hashAlgorithm`, `chunkSize`, `chunkCount`, `totalSize`, `encryptionAlgorithm`, `storageBackend`, `chunks`; each chunk has `index`, `plainHash`, `cipherHash`, `size`, `objectPath`, `checksumAlgorithm` |
| `record-platform-proof-merkle.v2` | `schemaVersion`, `evidenceType`, `evidenceHash`, `proofAlgorithm`, `merkleRoot`, `leafHash`, `leafIndex`, `proofPath`; each proof node has `position` and `hash` |
| `record-platform-proof-chain-receipt.v2` | `schemaVersion`, `chainRecordId`, nullable `fileTransactionHash`, nullable `batchTransactionHash`, `batchChainRoot`, `confirmationSource`, `contractRegistry` |
| `record-platform-proof-verification-policy.v2` | `schemaVersion`, `evidenceSchemas`, hash/Merkle rules, `chainReceiptPolicy`, `contractRegistryPolicy`, `signatureFormat`, `statusPolicy`, `zipPolicy`, `textEntryPolicy` |

All listed fields are required except the fields explicitly marked nullable; null optional fields are omitted from canonical JSON. `verification-policy.json` freezes the accepted source/transaction/root patterns, registry fingerprint field order and allowed values, fixed ZIP rules, LF rules, and lifecycle boundary. Its `contractRegistryPolicy` maps the ZIP field `abiFingerprint` to the registry entry's canonical `abiSha256` value.

Hash fields are not interchangeable:

| Field | Meaning |
| ----- | ------- |
| `contentHash` / `file.hash` | `sha256:` digest of the original complete file bytes |
| `chainRecordId` | Identifier returned for the historical single-file chain record |
| `manifestHash` | Canonical active chunk-manifest digest used as `MANIFEST_HASH` evidence |
| `cipherHash` | Digest of one stored encrypted object |
| `merkleRoot` / `batchChainRoot` | Root committed by the attestation batch |
| `abiFingerprint` | Canonical ABI SHA-256 from the immutable contract registry |

Proof signing uses a dedicated Ed25519 key and never falls back to JWT or file-encryption secrets. `(keyId, keyVersion)` is globally unique and permanently bound to one SPKI/fingerprint. The first issuance stores an immutable manifest/JWS/key snapshot; repeat export revalidates current evidence and rebuilds the same bytes without silently re-signing. A newer file version changes an older proof to `SUPERSEDED` only after the newer upload reaches `SUCCESS`.

`INVALID` is terminal and is assigned only when a previously persisted canonical manifest, compact JWS, signing-key identity, or immutable issuance snapshot deterministically drifts. The persisted reason is exactly `immutable_snapshot_validation_failed`. Storage HEAD failures/timeouts, Merkle or batch-receipt validation failures, registry read/validation failures, and other dependency failures reject only the current export and do not mutate lifecycle state. `REVOKED` and `INVALID` cannot be exported, restored, or revoked again. Signed `issuedStatus` is restricted to `ACTIVE` or `SUPERSEDED`.

Lifecycle endpoints:

| Method | Endpoint | Auth | Behavior |
| ------ | -------- | ---- | -------- |
| POST | `/api/v1/files/attestation-leaves/{leafId}/proof-status/revoke` | Bearer + tenant + owner/admin | Idempotently changes current status to `REVOKED`; optional body: `{"reason":"..."}` |
| GET | `/api/v1/public/proofs/{proofId}/status` | Public | Returns `ACTIVE`, `REVOKED`, `SUPERSEDED`, or `INVALID`; response is not cacheable |
| GET | `/api/v1/public/proof-keys/{keyId}/versions/{keyVersion}` | Public | Returns the versioned Ed25519 SPKI and SHA-256 fingerprint; no private key or tenant/file IDs |

`issuedAt` is captured at the first successful Ed25519 signing operation, not backdated to the leaf or batch creation time; deterministic rebuilds reuse the persisted value and original JWS. `issuedStatus` is the signed issuance-time snapshot. Verifiers must always resolve `statusLocation` and must not interpret the immutable snapshot as the current lifecycle state. `ProofStatusVO.statusVersion` is serialized as a decimal JSON string so values remain lossless in JavaScript. Public status and key responses expose no tenant ID, internal file ID, leaf ID, signing private key, RPC credential, decrypt key, or full `file_param`. The two public verification endpoints cumulatively share one tenant-independent, fixed 120-request/60-second bucket per canonical trusted client IP, so their 121st combined request is rejected regardless of JWT tenant or role. The default identity is the direct socket peer; forwarding headers are used only when the immediate peer matches the explicitly configured numeric trusted-proxy allowlist. Revoke is limited to 10 requests per user per 60 seconds (30 for admin/monitor roles).

#### Legacy JSON compatibility

The deprecated JSON routes still return `proof-bundle.v1.1` for existing integrations. They contain public file/storage/Merkle/chain/registry fields and required `verificationPolicy` suite metadata, but remain `UNSIGNED-V1`. They must not be treated as an authentic signed proof and continue to reject `MANIFEST_HASH` production leaves whose semantics the legacy verifier cannot represent safely.

The compatibility fields have separate, non-interchangeable meanings:

| Field | Meaning |
| ----- | ------- |
| `file.fileHash` | Historical single-file chain record ID and Merkle leaf preimage; it is not the original-file SHA-256 |
| `storage.objects[].plainHash` | SHA-256 of one original plaintext chunk |
| `storage.objects[].cipherHash` | Digest of one stored object/ciphertext chunk |
| `storage.objects[].size` | Stored object/ciphertext length, also checked against storage `contentLength` |
| `storage.objects[].plainSize` | Original plaintext chunk length used to segment the supplied file before checking `plainHash` |

New v1.1 exports always include `plainSize`, using the manifest's explicit plaintext length or `size` only when the producer has no separate plaintext length. A historical object that omits `plainSize` may use `size` solely when normalized `plainHash` and `cipherHash` are equal; within this unsigned compatibility evidence, that equality is accepted as the unencrypted fallback condition rather than as cryptographic proof. An encrypted or ambiguous historical object without `plainSize` fails with `MISSING_REQUIRED_FIELD` at the exact `storage.objects[i].plainSize` path. Missing `plainHash` fails at its own field. The verifier never substitutes `file.fileHash`, `cipherHash`, `size`, or any other evidence for plaintext content evidence.

The verifier consumes objects in their declared order and requires contiguous indexes. Original bytes are segmented by `plainSize` and checked against each `plainHash`; the Merkle leaf is independently recomputed from `file.fileHash`. A structurally correct exporter round trip therefore has no content/chain mismatch, but still returns `AUTHENTICITY_NOT_VERIFIED` because unsigned JSON can be rewritten as a whole. Only signed ZIP v2 can establish issuer authenticity.

`verificationPolicy.algorithmSuite`, `signatureSuite`, `kemSuite`, and `proofSuite` are required fields. Offline verification rejects missing or unsupported suite metadata with `UNSUPPORTED_ALGORITHM`.

`chain.batchConfirmationSource` records how the Merkle root was confirmed. Normal writes use `CHAIN_WRITE`. If a transaction committed but its response was lost, reconciliation uses `CHAIN_QUERY_BEFORE_WRITE` or `CHAIN_QUERY_AFTER_WRITE`; in that case `batchTransactionHash` may be absent because the contract getter can recover the business record but not the historical receipt hash. `batchChainFileHash` remains required and must equal the Merkle root.

`chain.contractRegistry` is required in `proof-bundle.v1.1` and is the exact `Sharing` registry entry bound before the batch chain write. It contains no RPC URL, certificate, private key, or shared token.

The OpenAPI required sets are exact. All nine top-level fields (`contractVersion`, `manifest`, `file`, `storage`, `merkle`, `chain`, `issuer`, `verificationPolicy`, and `verificationGuide`) are required. Within `chain`, only `batchChainFileHash` and `contractRegistry` are required; `batchTransactionHash`, `fileTransactionHash`, and `batchConfirmationSource` are optional and nullable compatibility fields. Within `contractRegistry`, every field in the table below is required except `groupId`, `deploymentTransactionHash`, and `deploymentBlockNumber`. `groupId` is conditionally required for FISCO and null for Besu. Deployment transaction and block are optional nullable legacy metadata, but they must either both be present or both be absent.

| Field | Type | Meaning |
| ----- | ---- | ------- |
| `schemaVersion` | string | `record-platform-contract-registry-entry.v1` |
| `registryFingerprint` | string | SHA-256 over all stable entry fields in the documented entry order |
| `contractName` | string | Must be `Sharing` for a batch proof |
| `semanticVersion` | string | Contract artifact semantic version |
| `chainType` | string | `LOCAL_FISCO`, `BSN_FISCO`, or `BSN_BESU` |
| `chainId` | string | Chain ID returned by the active node |
| `groupId` | string/null | Required for FISCO; absent for Besu |
| `contractAddress` | string | Lowercase non-zero 20-byte address |
| `abiFingerprintAlgorithm` | string | `ABI-CANONICAL-JSON-SHA256-V1` |
| `abiSha256` | string | Canonical ABI fingerprint |
| `artifactBytecodeSha256` | string | Signed ECC/SM creation-bytecode fingerprint used by the active chain |
| `onChainCodeSha256` | string | Runtime-code fingerprint observed at the configured address |
| `deploymentTransactionHash` | string/null | Optional deployment transaction; paired with block number |
| `deploymentBlockNumber` | integer/null | Optional non-negative deployment block; paired with transaction hash |
| `status` | string | `ACTIVE`, `DEPRECATED`, or `REVOKED` snapshot status |
| `effectiveAt` | string | ISO-8601 effective time |
| `upgradeStrategy` | string | `REDEPLOY_ADDRESS` |

Export fails closed when the persisted registry JSON and denormalized batch columns disagree, when the snapshot is missing, or when its status is `REVOKED`. Offline verification recomputes `registryFingerprint`; missing, structurally invalid, or tampered fields produce `CONTRACT_REGISTRY_INVALID`, while a `REVOKED` snapshot produces `CONTRACT_REVOKED`. Deployment transaction/block may both be absent for a legacy deployment whose historical receipt cannot be reconstructed; one without the other is invalid.

---

## 5. Image Module

Base Path: `/api/v1/images`

### 5.1 Upload Avatar

Upload user avatar image.

```
POST /api/v1/images/upload/avatar
```

**Authentication**: Bearer Token

**Form Data**:

| Parameter | Type          | Required | Description              |
| --------- | ------------- | -------- | ------------------------ |
| file      | MultipartFile | Yes      | Avatar image (max 100KB) |

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": "/api/v1/images/download/images/avatar/xxx.jpg"
}
```

---

### 5.2 Upload Image

Upload a general image.

```
POST /api/v1/images/upload/image
```

**Authentication**: Bearer Token

**Form Data**:

| Parameter | Type          | Required | Description          |
| --------- | ------------- | -------- | -------------------- |
| file      | MultipartFile | Yes      | Image file (max 5MB) |

---

### 5.3 Download Image

Download an image by path.

```
GET /api/v1/images/download/images/**
```

**Authentication**: None

**Response**: Binary image data with `Content-Type: image/jpeg`

---

## 6. Conversation Module

Base Path: `/api/v1/conversations`

### 6.1 Get Conversation List

Get user's conversation list (paginated).

```
GET /api/v1/conversations
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 20) |

**Response (ConversationVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "records": [
      {
        "id": "conv123",
        "otherUserId": "user456",
        "otherUsername": "jane",
        "otherAvatar": "/api/v1/images/download/images/avatar/xxx.jpg",
        "lastMessageContent": "Hello!",
        "lastMessageType": "text",
        "lastMessageAt": "2025-01-01T12:00:00.000Z",
        "unreadCount": 2
      }
    ],
    "total": 10,
    "current": 1
  }
}
```

---

### 6.2 Get Conversation Detail

Get conversation details with message history.

```
GET /api/v1/conversations/{id}
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter | Type   | Description                |
| --------- | ------ | -------------------------- |
| id        | string | Conversation ID (external) |

**Query Parameters**:

| Parameter | Type | Required | Description                      |
| --------- | ---- | -------- | -------------------------------- |
| pageNum   | int  | No       | Message page number (default: 1) |
| pageSize  | int  | No       | Messages per page (default: 50)  |

**Response (ConversationDetailVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "id": "conv123",
    "otherUserId": "user456",
    "otherUsername": "jane",
    "otherAvatar": "/avatar/xxx.jpg",
    "messages": [
      {
        "id": "msg123",
        "senderId": "user456",
        "senderUsername": "jane",
        "senderAvatar": "/avatar/xxx.jpg",
        "content": "Hello!",
        "contentType": "text",
        "isMine": false,
        "isRead": true,
        "createTime": "2025-01-01T12:00:00.000Z"
      }
    ],
    "hasMore": false,
    "totalMessages": 5
  }
}
```

---

### 6.3 Get Unread Count

Get number of unread conversations.

```
GET /api/v1/conversations/unread-count
```

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "count": 3
  }
}
```

---

### 6.4 Mark as Read

Mark all messages in a conversation as read.

```
PUT /api/v1/conversations/{id}/read-status
```

---

### 6.5 Delete Conversation

Delete a conversation.

```
DELETE /api/v1/conversations/{id}
```

---

## 7. Message Module

Base Path: `/api/v1/messages`

### 7.1 Send Message

Send a private message.

```
POST /api/v1/messages
```

**Authentication**: Bearer Token

**Request Body (SendMessageVO)**:

```json
{
  "receiverId": "user456",
  "content": "Hello!",
  "contentType": "text"
}
```

| Field       | Type   | Required | Description                                           |
| ----------- | ------ | -------- | ----------------------------------------------------- |
| receiverId  | string | Yes      | Recipient's external ID                               |
| content     | string | Yes      | Message content                                       |
| contentType | string | No       | Content type: `text`, `image`, `file` (default: text) |

**Response (MessageVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "id": "msg123",
    "senderId": "user123",
    "content": "Hello!",
    "contentType": "text",
    "isMine": true,
    "isRead": false,
    "createTime": "2025-01-01T12:00:00.000Z"
  }
}
```

---

### 7.2 Send Message to User

Send a message directly to a user by ID.

```
POST /api/v1/messages
```

**Query Parameters**:

| Parameter   | Type   | Required | Description                  |
| ----------- | ------ | -------- | ---------------------------- |
| content     | string | Yes      | Message content              |
| contentType | string | No       | Content type (default: text) |

---

### 7.3 Get Unread Message Count

Get total number of unread messages.

```
GET /api/v1/messages/unread-count
```

---

## 8. Announcement Module

Base Path: `/api/v1/announcements`

### 8.1 Get Announcement List (User)

Get published announcements.

```
GET /api/v1/announcements
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 10) |

**Response (AnnouncementVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "records": [
      {
        "id": "ann123",
        "title": "System Maintenance",
        "content": "Scheduled maintenance on...",
        "priority": 1,
        "priorityDesc": "Important",
        "pinned": true,
        "publishTime": "2025-01-01T00:00:00.000Z",
        "expireTime": null,
        "status": 1,
        "statusDesc": "Published",
        "publisherId": "admin123",
        "publisherName": "Admin",
        "read": false,
        "createTime": "2025-01-01T00:00:00.000Z"
      }
    ]
  }
}
```

**Priority Values**: 0 = Normal, 1 = Important, 2 = Urgent
**Status Values**: 0 = Draft, 1 = Published

---

### 8.2 Get Announcement Detail

```
GET /api/v1/announcements/{id}
```

---

### 8.3 Get Unread Count

```
GET /api/v1/announcements/unread-count
```

---

### 8.4 Mark as Read

```
PUT /api/v1/announcements/{id}/read-status
```

---

### 8.5 Mark All as Read

```
PUT /api/v1/announcements/read-status
```

---

### 8.6 Get All Announcements (Admin)

```
GET /api/v1/admin/announcements
```

**Authentication**: Bearer Token + `announcement:admin` permission

---

### 8.7 Publish Announcement (Admin)

```
POST /api/v1/announcements
```

**Authentication**: Bearer Token + `announcement:admin` permission

**Request Body (AnnouncementCreateVO)**:

```json
{
  "title": "System Maintenance",
  "content": "Scheduled maintenance on...",
  "priority": 1,
  "isPinned": 1,
  "publishTime": null,
  "expireTime": null,
  "status": 1
}
```

---

### 8.8 Update Announcement (Admin)

```
PUT /api/v1/announcements/{id}
```

---

### 8.9 Delete Announcement (Admin)

```
DELETE /api/v1/announcements/{id}
```

---

## 9. Ticket Module

Base Path: `/api/v1/tickets`

### 9.1 Get My Tickets

Get current user's tickets.

```
GET /api/v1/tickets
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type   | Required | Description                  |
| --------- | ------ | -------- | ---------------------------- |
| ticketNo  | string | No       | Ticket number filter         |
| status    | int    | No       | Status filter                |
| priority  | int    | No       | Priority filter              |
| keyword   | string | No       | Search in title/content      |
| pageNum   | int    | No       | Page number (default: 1)     |
| pageSize  | int    | No       | Items per page (default: 10) |

**Response (TicketVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "records": [
      {
        "id": "ticket123",
        "ticketNo": "TK-20250101-001",
        "title": "Cannot upload files",
        "priority": 2,
        "priorityDesc": "High",
        "status": 1,
        "statusDesc": "Processing",
        "creatorId": "user123",
        "creatorName": "john",
        "assigneeId": "admin123",
        "assigneeName": "Admin",
        "replyCount": 3,
        "createTime": "2025-01-01T00:00:00.000Z",
        "updateTime": "2025-01-01T12:00:00.000Z",
        "closeTime": null
      }
    ]
  }
}
```

**Status Values**: 0 = Pending, 1 = Processing, 2 = Pending Confirm, 3 = Completed, 4 = Closed
**Priority Values**: 0 = Low, 1 = Medium, 2 = High

---

### 9.2 Get Ticket Detail

```
GET /api/v1/tickets/{id}
```

**Response (TicketDetailVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "id": "ticket123",
    "ticketNo": "TK-20250101-001",
    "title": "Cannot upload files",
    "content": "When I try to upload...",
    "priority": 2,
    "priorityDesc": "High",
    "status": 1,
    "statusDesc": "Processing",
    "attachments": [
      {
        "id": "att123",
        "fileId": "file456",
        "fileName": "screenshot.png",
        "fileSize": 102400,
        "fileSizeReadable": "100 KB"
      }
    ],
    "replies": [
      {
        "id": "reply123",
        "replierId": "admin123",
        "replierName": "Admin",
        "replierAvatar": "/avatar/xxx.jpg",
        "content": "We are looking into this...",
        "isInternal": false,
        "isAdmin": true,
        "attachments": [],
        "createTime": "2025-01-01T14:00:00.000Z"
      }
    ]
  }
}
```

---

### 9.3 Create Ticket

```
POST /api/v1/tickets
```

**Request Body (TicketCreateVO)**:

```json
{
  "title": "Cannot upload files",
  "content": "When I try to upload files, I get an error...",
  "priority": 1,
  "attachmentIds": ["att123"]
}
```

---

### 9.4 Reply to Ticket

```
POST /api/v1/tickets/{id}/reply
```

**Request Body (TicketReplyVO)**:

```json
{
  "content": "Thank you for the response...",
  "isInternal": false,
  "attachmentIds": []
}
```

---

### 9.5 Close Ticket

```
POST /api/v1/tickets/{id}/close
```

---

### 9.6 Confirm Ticket Completion

```
POST /api/v1/tickets/{id}/confirm
```

---

### 9.7 Get Pending Count

```
GET /api/v1/tickets/pending-count
```

---

### 9.8 Get All Tickets (Admin)

```
GET /api/v1/admin/tickets
```

**Authentication**: Bearer Token + `ticket:admin` permission

---

### 9.9 Assign Ticket (Admin)

```
PUT /api/v1/admin/tickets/{ticketId}/assignee
```

**Query Parameters**:

| Parameter  | Type   | Required | Description            |
| ---------- | ------ | -------- | ---------------------- |
| assigneeId | string | Yes      | Assignee's external ID |

---

### 9.10 Update Ticket Status (Admin)

```
PUT /api/v1/admin/tickets/{ticketId}/status
```

**Query Parameters**:

| Parameter | Type | Required | Description      |
| --------- | ---- | -------- | ---------------- |
| status    | int  | Yes      | New status (0-4) |

---

### 9.11 Get Admin Pending Count

```
GET /api/v1/admin/tickets/pending-count
```

---

## 10. Permission Module (Admin)

Base Path: `/api/v1/system/permissions`

**Authentication**: Bearer Token + `system:admin` permission required for all endpoints

### 10.1 List Permissions

```
GET /api/v1/system/permissions/list
```

**Query Parameters**:

| Parameter | Type   | Required | Description                  |
| --------- | ------ | -------- | ---------------------------- |
| module    | string | No       | Filter by module name        |
| pageNum   | int    | No       | Page number (default: 1)     |
| pageSize  | int    | No       | Items per page (default: 20) |

---

### 10.2 List Modules

```
GET /api/v1/system/permissions/modules
```

---

### 10.3 Create Permission

```
POST /api/v1/system/permissions
```

**Request Body**:

```json
{
  "code": "file:delete",
  "name": "Delete File",
  "module": "file",
  "action": "delete",
  "description": "Permission to delete files"
}
```

---

### 10.4 Update Permission

```
PUT /api/v1/system/permissions/{id}
```

---

### 10.5 Delete Permission

```
DELETE /api/v1/system/permissions/{id}
```

---

### 10.6 Get Role Permissions

```
GET /api/v1/system/permissions/roles/{role}
```

**Path Parameters**:

| Parameter | Type   | Description                           |
| --------- | ------ | ------------------------------------- |
| role      | string | Role name: `user`, `admin`, `monitor` |

---

### 10.7 Grant Permission to Role

```
POST /api/v1/system/roles/{role}/permissions
```

**Request Body**:

```json
{
  "permissionCode": "file:delete"
}
```

---

### 10.8 Revoke Permission from Role

```
DELETE /api/v1/system/roles/{role}/permissions/{permissionCode}
```

**Query Parameters**:

| Parameter      | Type   | Required | Description               |
| -------------- | ------ | -------- | ------------------------- |
| permissionCode | string | Yes      | Permission code to revoke |

---

## 11. Audit Module (Admin)

Base Path: `/api/v1/system/audit`

**Authentication**: Bearer Token + Admin or Monitor role required

### 11.1 Get Audit Overview

```
GET /api/v1/system/audit/overview
```

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "totalOperations": 15234,
    "todayOperations": 456,
    "errorCount": 23,
    "activeUsers": 12
  }
}
```

---

### 11.2 Query Operation Logs

```
GET /api/v1/system/audit/logs
POST /api/v1/system/audit/logs/query
```

**Request Query Parameters (GET /logs)**:

| Parameter     | Type    | Required | Description                             |
| ------------- | ------- | -------- | --------------------------------------- |
| pageNum       | int     | No       | Current page number (default: 1)        |
| pageSize      | int     | No       | Page size (default: 10)                 |
| userId        | string  | No       | User ID                                 |
| username      | string  | No       | Username (LIKE)                         |
| module        | string  | No       | Module (LIKE)                           |
| operationType | string  | No       | Operation type                          |
| status        | int     | No       | Status (0=success, 1=fail)              |
| requestIp     | string  | No       | Request IP                              |
| startTime     | string  | No       | Start time (yyyy-MM-dd HH:mm:ss)        |
| endTime       | string  | No       | End time (yyyy-MM-dd HH:mm:ss)          |

**Request Body (POST /logs/query, AuditLogQueryVO)**:

```json
{
  "pageNum": 1,
  "pageSize": 10,
  "userId": "user123",
  "username": "john",
  "module": "文件操作",
  "operationType": "删除",
  "status": 0,
  "requestIp": "192.168.1.1",
  "startTime": "2025-01-01 00:00:00",
  "endTime": "2025-01-31 23:59:59"
}
```

---

### 11.3 Get Log Detail

```
GET /api/v1/system/audit/logs/{id}
```

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "id": "1234567890",
    "userId": "user123",
    "username": "john_doe",
    "action": "DELETE",
    "module": "文件操作",
    "detail": "{\"fileHash\": \"abc123...\"}",
    "ip": "192.168.1.100",
    "status": 0,
    "errorMessage": null,
    "duration": 156,
    "createTime": "2025-01-10 14:30:00"
  }
}
```

---

### 11.4 Export Logs

```
POST /api/v1/system/audit/logs/export
```

**Response**: Excel file download (.xlsx)

---

### 11.5 Get High Frequency Operations

```
GET /api/v1/system/audit/high-frequency
```

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": [
    {
      "userId": "user123",
      "username": "john_doe",
      "requestIp": "192.168.1.100",
      "operationCount": 156,
      "startTime": "2025-01-10 14:25:00",
      "endTime": "2025-01-10 14:30:00",
      "timeSpanSeconds": 300
    }
  ]
}
```

---

### 11.6 Get Sensitive Operations

```
POST /api/v1/system/audit/sensitive/page
```

---

### 11.7 Get Error Statistics

```
GET /api/v1/system/audit/error-stats
```

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": [
    {
      "module": "文件操作",
      "operationType": "上传",
      "errorMsg": "Storage quota exceeded",
      "errorCount": 15,
      "firstOccurrence": "2025-01-08 10:00:00",
      "lastOccurrence": "2025-01-10 14:00:00"
    }
  ]
}
```

---

### 11.8 Get Time Distribution

```
GET /api/v1/system/audit/time-distribution
```

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": [
    {
      "hourOfDay": 14,
      "dayOfWeek": 2,
      "operationCount": 234
    },
    {
      "hourOfDay": 10,
      "dayOfWeek": 0,
      "operationCount": 189
    }
  ]
}
```

---

### 11.9 Get Audit Configs

```http
GET /api/v1/system/audit/configs
```

Authorized tenant audit readers receive only validated numeric registry values and code-owned descriptions. The allowed keys are `HIGH_FREQ_THRESHOLD`, `FAILED_LOGIN_THRESHOLD`, `ERROR_RATE_THRESHOLD`, and `LOG_RETENTION_DAYS`. Corrupt or missing values are omitted; arbitrary stored configuration text, IDs, and timestamps are not part of the safe projection.

```json
{
  "code": 200,
  "message": "success",
  "data": [
    {
      "configKey": "HIGH_FREQ_THRESHOLD",
      "configValue": "100",
      "description": "Operations per five-minute audit window"
    }
  ]
}
```

---

### 11.10 Retired Audit Config Write

```http
PUT /api/v1/system/audit/configs
```

This endpoint is deprecated and always denied. Tenant administrators and monitors, including legacy tenant-zero administrators, cannot modify global configuration. Use `PUT /api/v1/platform/configuration/{key}` with a platform identity, UUID `Idempotency-Key`, `reason`, `value`, and `expectedVersion`. See [Platform Control Plane](#22-platform-control-plane).

---

### 11.11 Check Anomalies

```
POST /api/v1/system/audit/anomalies/check
```

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "hasAnomalies": true,
    "highFrequencyUsers": 2,
    "failedLoginUsers": 1,
    "errorRatePercent": 5.23,
    "thresholds": {
      "highFrequency": 100,
      "failedLogin": 5,
      "errorRate": 10
    }
  }
}
```

---

### 11.12 Backup Logs

```
POST /api/v1/system/audit/logs/backups
```

**Query Parameters**:

| Parameter         | Type    | Required | Description                                |
| ----------------- | ------- | -------- | ------------------------------------------ |
| days              | int     | No       | Days before today to backup (default: 180) |
| deleteAfterBackup | boolean | No       | Delete after backup (default: false)       |

---

## 12. SSE Module

Base Path: `/api/v1/sse`

Server-Sent Events for real-time push notifications.

### 12.1 Connect

Establish SSE connection for real-time updates.

```
GET /api/v1/sse/connect?token=<sseToken>&x-tenant-id=<tenantHint>
```

**Authentication**: Short-lived SSE token in query param (`token`), obtained via `POST /api/v1/auth/tokens/sse` with Bearer JWT.

`X-Tenant-ID` header, `x-tenant-id` query (or legacy `tenantId` query) only locate the existing tenant-scoped Redis token key. The atomically consumed token supplies the trusted tenant, user, and role; a mismatch, replay, expiry, damaged payload, or Redis failure creates no emitter. Raw one-time tokens are not persisted in operation audit parameters.

**Response**: `text/event-stream`

**Event Types**:

- `connected` - Connection established
- `heartbeat` - Keepalive heartbeat
- `message-received` - New private message
- `file-record-success` - File attestation succeeded
- `file-record-failed` - File attestation failed
- `announcement-published` - New announcement
- `ticket-updated` - Ticket update
- `badge-update` - Badge count update
- `friend-request` - New friend request
- `friend-accepted` - Friend request accepted
- `friend-share` - Friend share notification
- `audit-alert` - Audit anomaly alert

---

### 12.2 Disconnect

Close SSE connection.

```
DELETE /api/v1/sse/disconnect
```

---

### 12.3 Get Status

Check connection status.

```
GET /api/v1/sse/status
```

**Response**:

```json
{
  "connected": true,
  "onlineCount": 15
}
```

---

## 13. File Admin Module (Admin)

Base Path: `/api/v1/admin/files`

**Authentication**: Bearer Token + Admin role required (`@PreAuthorize("isAdmin()")`)

This module provides administrative file and share management capabilities including:
- Cross-user file viewing and management
- File provenance (sharing chain) tracking
- Share access audit logs and statistics
- Force deletion and status updates

---

### 13.1 Get All Files (Paginated)

Get all files across all users with filtering options.

```
GET /api/v1/admin/files
```

**Query Parameters**:

| Parameter    | Type    | Required | Description                   |
| ------------ | ------- | -------- | ----------------------------- |
| keyword      | string  | No       | Search by filename or hash    |
| status       | int     | No       | Filter by status (0-3)        |
| ownerId      | string  | No       | Filter by owner external ID   |
| ownerName    | string  | No       | Filter by owner name          |
| originalOnly | boolean | No       | Only show original uploads    |
| sharedOnly   | boolean | No       | Only show files from shares   |
| startTime    | string  | No       | Filter by create time (start) |
| endTime      | string  | No       | Filter by create time (end)   |
| pageNum      | int     | No       | Page number (default: 1)      |
| pageSize     | int     | No       | Items per page (default: 20)  |

**Response (AdminFileVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "records": [
      {
        "id": "file123",
        "fileName": "document.pdf",
        "fileHash": "abc123hash",
        "fileSize": 1024000,
        "contentType": "application/pdf",
        "status": 1,
        "statusDesc": "已完成",
        "ownerId": "user123",
        "ownerName": "john",
        "originOwnerId": "user100",
        "originOwnerName": "alice",
        "sharedFromUserId": "user100",
        "sharedFromUserName": "alice",
        "isOriginal": false,
        "depth": 1,
        "transactionHash": "0x123...",
        "blockNumber": 12345,
        "refCount": 3,
        "createTime": "2025-01-01T00:00:00.000Z",
        "updateTime": "2025-01-01T12:00:00.000Z"
      }
    ],
    "total": 100,
    "size": 20,
    "current": 1,
    "pages": 5
  }
}
```

**Response Fields**:

| Field             | Type    | Description                                    |
| ----------------- | ------- | ---------------------------------------------- |
| isOriginal        | boolean | True if file was uploaded by current owner     |
| depth             | int     | Share chain depth (0=original, 1=first share)  |
| sharedFromUserId  | string  | ID of user who shared this file to owner       |
| originOwnerId     | string  | ID of original uploader                        |
| refCount          | int     | Number of users who saved this file via shares |

---

### 13.2 Get File Detail (with Audit Info)

Get comprehensive file details including provenance chain and recent access logs.

```
GET /api/v1/admin/files/{id}
```

**Path Parameters**:

| Parameter | Type   | Description          |
| --------- | ------ | -------------------- |
| id        | string | File external ID     |

**Response (AdminFileDetailVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "id": "file123",
    "fileName": "document.pdf",
    "fileHash": "abc123hash",
    "fileSize": 1024000,
    "contentType": "application/pdf",
    "status": 1,
    "statusDesc": "已完成",
    "createTime": "2025-01-01T00:00:00.000Z",
    "updateTime": "2025-01-01T12:00:00.000Z",
    "ownerId": "user123",
    "ownerName": "john",
    "originOwnerId": "user100",
    "originOwnerName": "alice",
    "sharedFromUserId": "user200",
    "sharedFromUserName": "bob",
    "isOriginal": false,
    "depth": 2,
    "saveShareCode": "XYZ789",
    "provenanceChain": [
      {
        "userId": "user100",
        "userName": "alice",
        "fileId": "file100",
        "depth": 0,
        "shareCode": null,
        "time": "2025-01-01T00:00:00.000Z"
      },
      {
        "userId": "user200",
        "userName": "bob",
        "fileId": "file200",
        "depth": 1,
        "shareCode": "ABC123",
        "time": "2025-01-02T00:00:00.000Z"
      },
      {
        "userId": "user123",
        "userName": "john",
        "fileId": "file123",
        "depth": 2,
        "shareCode": "XYZ789",
        "time": "2025-01-03T00:00:00.000Z"
      }
    ],
    "transactionHash": "0x123...",
    "blockNumber": 12345,
    "refCount": 3,
    "relatedShares": [
      {
        "shareCode": "ABC123",
        "sharerName": "alice",
        "shareType": 1,
        "status": 1,
        "createTime": "2025-01-01T00:00:00.000Z",
        "expireTime": null,
        "accessCount": 15
      }
    ],
    "recentAccessLogs": [
      {
        "actionType": 1,
        "actionTypeDesc": "查看",
        "actorUserId": "user456",
        "actorUserName": "visitor",
        "actorIp": "192.168.1.1",
        "accessTime": "2025-01-01T12:00:00.000Z"
      }
    ]
  }
}
```

---

### 13.3 Update File Status

Update the status of a file (e.g., mark as deleted, failed).

```
PUT /api/v1/admin/files/{id}/status
```

**Path Parameters**:

| Parameter | Type   | Description      |
| --------- | ------ | ---------------- |
| id        | string | File external ID |

**Request Body (UpdateFileStatusVO)**:

```json
{
  "status": 2,
  "reason": "Violation of terms of service"
}
```

| Field  | Type   | Required | Description                |
| ------ | ------ | -------- | -------------------------- |
| status | int    | Yes      | New status (`-1`, `0`, `1`, or `2`). `1` is idempotent only for an already successful file; this endpoint cannot promote an unfinished file to success. |
| reason | string | No       | Reason for status change   |

**Response**:

```json
{
  "code": 200,
  "message": "文件状态已更新",
  "data": null
}
```

---

### 13.4 Force Delete File (Physical)

Permanently delete a file and all associated data.

```
DELETE /api/v1/admin/files/{id}
```

**Path Parameters**:

| Parameter | Type   | Description      |
| --------- | ------ | ---------------- |
| id        | string | File external ID |

**Query Parameters**:

| Parameter | Type   | Required | Description     |
| --------- | ------ | -------- | --------------- |
| reason    | string | No       | Deletion reason |

**Response**:

```json
{
  "code": 200,
  "message": "文件已删除",
  "data": null
}
```

---

### 13.5 Rotate File Key Envelopes

Rewrap all active key envelopes for a file to the currently configured key version.

```
POST /api/v1/admin/files/{id}/key-envelopes/rotate
```

**Authentication**: Bearer Token + Admin role

**Path Parameters**:

| Parameter | Type   | Description      |
| --------- | ------ | ---------------- |
| id        | string | File external ID |

**Request Body (RotateKeyEnvelopeVO)**:

```json
{
  "reason": "scheduled key rotation"
}
```

The active envelope rows must include complete crypto-suite metadata. Missing `algorithmSuite`, `signatureSuite`, `kemSuite`, or `proofSuite` is treated as corrupt key-envelope state and the rotation fails.

**Response (KeyEnvelopeRotationResultVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "fileId": "9P6q...",
    "fileHash": "sha256:file",
    "targetKeyVersion": 2,
    "rotatedCount": 3,
    "skippedCount": 0
  }
}
```

---

### 13.6 Get All Shares (Paginated)

Get all shares across all users with filtering and statistics.

```
GET /api/v1/admin/files/shares
```

**Query Parameters**:

| Parameter  | Type   | Required | Description                              |
| ---------- | ------ | -------- | ---------------------------------------- |
| keyword    | string | No       | Search by share code                     |
| status     | int    | No       | Filter: 0=cancelled, 1=active, 2=expired |
| shareType  | int    | No       | Share type filter                        |
| sharerId   | string | No       | Filter by sharer external ID             |
| sharerName | string | No       | Filter by sharer name                    |
| startTime  | string | No       | Filter by create time (start)            |
| endTime    | string | No       | Filter by create time (end)              |
| pageNum    | int    | No       | Page number (default: 1)                 |
| pageSize   | int    | No       | Items per page (default: 20)             |

**Response (AdminShareVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "records": [
      {
        "id": "share123",
        "shareCode": "ABC123",
        "sharerId": "user123",
        "sharerName": "john",
        "shareType": 1,
        "shareTypeDesc": "公开分享",
        "status": 1,
        "statusDesc": "有效",
        "fileCount": 3,
        "fileHashes": ["hash1", "hash2", "hash3"],
        "fileNames": ["doc1.pdf", "doc2.pdf", "doc3.pdf"],
        "accessCount": 25,
        "maxAccess": 100,
        "hasPassword": false,
        "createTime": "2025-01-01T00:00:00.000Z",
        "expireTime": "2025-02-01T00:00:00.000Z",
        "viewCount": 20,
        "downloadCount": 4,
        "saveCount": 1,
        "uniqueActors": 8
      }
    ],
    "total": 50,
    "size": 20,
    "current": 1,
    "pages": 3
  }
}
```

---

### 13.7 Force Cancel Share

Cancel a share regardless of ownership.

```
DELETE /api/v1/admin/files/shares/{shareCode}
```

**Path Parameters**:

| Parameter | Type   | Description |
| --------- | ------ | ----------- |
| shareCode | string | Share code  |

**Query Parameters**:

| Parameter | Type   | Required | Description        |
| --------- | ------ | -------- | ------------------ |
| reason    | string | No       | Cancellation reason|

**Response**:

```json
{
  "code": 200,
  "message": "分享已取消",
  "data": null
}
```

---

### 13.8 Get Share Access Logs

Get detailed access logs for a specific share.

```
GET /api/v1/admin/files/shares/{shareCode}/logs
```

**Path Parameters**:

| Parameter | Type   | Description |
| --------- | ------ | ----------- |
| shareCode | string | Share code  |

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 20) |

**Response (ShareAccessLogVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "records": [
      {
        "id": "log123",
        "shareCode": "ABC123",
        "actionType": 1,
        "actionTypeDesc": "查看",
        "actorUserId": "user456",
        "actorUserName": "visitor",
        "actorIp": "192.168.1.1",
        "actorUa": "Mozilla/5.0...",
        "fileHash": null,
        "fileName": null,
        "accessTime": "2025-01-01T12:00:00.000Z"
      },
      {
        "id": "log124",
        "shareCode": "ABC123",
        "actionType": 2,
        "actionTypeDesc": "下载",
        "actorUserId": "user456",
        "actorUserName": "visitor",
        "actorIp": "192.168.1.1",
        "actorUa": "Mozilla/5.0...",
        "fileHash": "abc123hash",
        "fileName": "document.pdf",
        "accessTime": "2025-01-01T12:05:00.000Z"
      }
    ],
    "total": 50,
    "size": 20,
    "current": 1,
    "pages": 3
  }
}
```

**Action Types**:

| Value | Action   | Description                |
| ----- | -------- | -------------------------- |
| 1     | View     | Viewed share page          |
| 2     | Download | Downloaded file from share |
| 3     | Save     | Saved file to account      |

---

### 13.9 Get Share Access Statistics

Get aggregated access statistics for a share.

```
GET /api/v1/admin/files/shares/{shareCode}/stats
```

**Path Parameters**:

| Parameter | Type   | Description |
| --------- | ------ | ----------- |
| shareCode | string | Share code  |

**Response (ShareAccessStatsVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "shareCode": "ABC123",
    "totalViews": 50,
    "totalDownloads": 10,
    "totalSaves": 3,
    "uniqueVisitors": 25,
    "anonymousVisitors": 15,
    "registeredVisitors": 10,
    "topFiles": [
      {
        "fileHash": "abc123hash",
        "fileName": "document.pdf",
        "downloadCount": 8
      }
    ],
    "recentActivity": [
      {
        "date": "2025-01-01",
        "views": 10,
        "downloads": 2
      }
    ]
  }
}
```

---

## 14. System Monitor Module (Admin)

Base Path: `/api/v1/system`

**Authentication**: Bearer Token + Admin or Monitor role required

### 14.1 Get System Statistics

```
GET /api/v1/system/stats
```

Returns overall system statistics including user counts, file counts, storage usage, and transaction counts.

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "totalUsers": 1523,
    "totalFiles": 45678,
    "totalStorage": 10737418240,
    "totalTransactions": 12345,
    "todayUploads": 56,
    "todayDownloads": 234
  }
}
```

| Field             | Type | Description                        |
| ----------------- | ---- | ---------------------------------- |
| totalUsers        | long | Total registered users             |
| totalFiles        | long | Total files stored                 |
| totalStorage      | long | Total storage used (bytes)         |
| totalTransactions | long | Total blockchain transactions      |
| todayUploads      | long | Files uploaded today               |
| todayDownloads    | long | File downloads today               |

---

### 14.2 Get Blockchain Status

```
GET /api/v1/system/chain-status
```

Returns the current blockchain status including block height, transaction counts, and health status.

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "blockNumber": 123456,
    "transactionCount": 98765,
    "failedTransactionCount": 12,
    "nodeCount": 4,
    "chainType": "LOCAL_FISCO",
    "healthy": true,
    "lastUpdateTime": 1704873600000
  }
}
```

| Field                  | Type    | Description                              |
| ---------------------- | ------- | ---------------------------------------- |
| blockNumber            | long    | Current block height                     |
| transactionCount       | long    | Total transactions on chain              |
| failedTransactionCount | long    | Failed transaction count                 |
| nodeCount              | int     | Number of blockchain nodes               |
| chainType              | string  | Chain type (LOCAL_FISCO, BSN_FISCO, etc) |
| healthy                | boolean | Whether the chain is healthy             |
| lastUpdateTime         | long    | Last update timestamp (ms)               |

---

### 14.3 Get System Health

```
GET /api/v1/system/health
```

Returns the health status of all system components including database, Redis, blockchain, and storage.

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "status": "UP",
    "components": {
      "database": {
        "status": "UP",
        "details": {
          "type": "MySQL",
          "version": "8.0.35"
        }
      },
      "redis": {
        "status": "UP",
        "details": {
          "version": "7.0.12"
        }
      },
      "blockchain": {
        "status": "UP",
        "details": {
          "nodeCount": 4,
          "blockHeight": 123456
        }
      },
      "storage": {
        "status": "UP",
        "details": {
          "activeNodes": 3,
          "totalNodes": 3
        }
      }
    },
    "uptime": 864000,
    "timestamp": "2025-01-10T15:00:00Z"
  }
}
```

| Field      | Type   | Description                      |
| ---------- | ------ | -------------------------------- |
| status     | string | Overall status (UP/DOWN/DEGRADED)|
| components | object | Individual component health      |
| uptime     | long   | System uptime in seconds         |
| timestamp  | string | Health check timestamp           |

---

### 14.4 Get Storage Capacity

```
GET /api/v1/system/storage-capacity
```

Returns storage capacity aggregation for cluster, nodes, and fault domains.

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "totalCapacityBytes": 4398046511104,
    "usedCapacityBytes": 1099511627776,
    "availableCapacityBytes": 3298534883328,
    "degraded": false,
    "source": "prometheus",
    "nodes": [
      {
        "nodeName": "node-a1",
        "faultDomain": "domain-a",
        "online": true,
        "totalCapacityBytes": 1099511627776,
        "usedCapacityBytes": 274877906944,
        "usagePercent": 25.0
      }
    ],
    "domains": [
      {
        "domainName": "domain-a",
        "nodeCount": 1,
        "onlineNodeCount": 1,
        "totalCapacityBytes": 1099511627776,
        "usedCapacityBytes": 274877906944,
        "usagePercent": 25.0
      }
    ]
  }
}
```

| Field | Type | Description |
| ----- | ---- | ----------- |
| totalCapacityBytes | long | Cluster total capacity (bytes) |
| usedCapacityBytes | long | Cluster used capacity (bytes) |
| availableCapacityBytes | long | Cluster available capacity (bytes) |
| degraded | boolean | True when partial metrics/fallback semantics are in effect |
| source | string | Data source marker (`prometheus`, `prometheus-partial`, `fallback-estimate`) |
| nodes | array | Node-level capacity details |
| domains | array | Fault-domain-level capacity details |

---

### 14.5 Get Monitor Metrics (Aggregated)

```
GET /api/v1/system/monitor
```

Returns aggregated monitoring metrics combining system stats, chain status, and health information.

**Response Example**:

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "stats": {
      "totalUsers": 1523,
      "totalFiles": 45678,
      "totalStorage": 10737418240,
      "totalTransactions": 12345,
      "todayUploads": 56,
      "todayDownloads": 234
    },
    "chainStatus": {
      "blockNumber": 123456,
      "transactionCount": 98765,
      "nodeCount": 4,
      "chainType": "LOCAL_FISCO",
      "healthy": true
    },
    "health": {
      "status": "UP",
      "uptime": 864000
    }
  }
}
```

---


## 15. Friend Module

Base Path: `/api/v1/friends`

### 15.1 Send Friend Request

```
POST /api/v1/friends/requests
```

**Authentication**: Bearer Token

**Request Body**:

```json
{
  "targetUserId": "user456",
  "message": "Hi, let's be friends!"
}
```

---

### 15.2 Get Received Friend Requests

```
GET /api/v1/friends/requests/received
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 20) |

---

### 15.3 Get Sent Friend Requests

```
GET /api/v1/friends/requests/sent
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 20) |

---

### 15.4 Update Friend Request Status

Accept or reject a friend request.

```
PUT /api/v1/friends/requests/{requestId}/status
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter | Type   | Description       |
| --------- | ------ | ----------------- |
| requestId | string | Friend request ID |

**Query Parameters**:

| Parameter | Type   | Required | Description                       |
| --------- | ------ | -------- | --------------------------------- |
| status    | string | Yes      | New status: `accepted`, `rejected` |

---

### 15.5 Cancel Friend Request

```
DELETE /api/v1/friends/requests/{requestId}
```

**Authentication**: Bearer Token

---

### 15.6 Get Pending Friend Request Count

```
GET /api/v1/friends/requests/pending-count
```

**Authentication**: Bearer Token

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": 3
}
```

---

### 15.7 Get Friends List

```
GET /api/v1/friends
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 20) |

---

### 15.8 Get All Friends (Selector)

Get all friends without pagination (for friend selector UI).

```
GET /api/v1/friends/all
```

**Authentication**: Bearer Token

---

### 15.9 Unfriend

Remove a friend.

```
DELETE /api/v1/friends/{friendId}
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter | Type   | Description                |
| --------- | ------ | -------------------------- |
| friendId  | string | Friend's external user ID  |

---

### 15.10 Update Friend Remark

```
PUT /api/v1/friends/{friendId}/remark
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter | Type   | Description                |
| --------- | ------ | -------------------------- |
| friendId  | string | Friend's external user ID  |

**Query Parameters**:

| Parameter | Type   | Required | Description  |
| --------- | ------ | -------- | ------------ |
| remark    | string | Yes      | Friend remark |

---

### 15.11 Search Users

Search users by username or nickname.

```
GET /api/v1/friends/search
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type   | Required | Description    |
| --------- | ------ | -------- | -------------- |
| keyword   | string | Yes      | Search keyword |

---

## 16. Friend File Share Module

Base Path: `/api/v1/friend-shares`

### 16.1 Share File to Friend

```
POST /api/v1/friend-shares
```

**Authentication**: Bearer Token

**Request Body**:

```json
{
  "friendId": "user456",
  "fileHash": "abc123hash",
  "message": "Check out this file!"
}
```

---

### 16.2 Get Received Friend Shares

```
GET /api/v1/friend-shares/received
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 20) |

---

### 16.3 Get Sent Friend Shares

```
GET /api/v1/friend-shares/sent
```

**Authentication**: Bearer Token

**Query Parameters**:

| Parameter | Type | Required | Description                  |
| --------- | ---- | -------- | ---------------------------- |
| pageNum   | int  | No       | Page number (default: 1)     |
| pageSize  | int  | No       | Items per page (default: 20) |

---

### 16.4 Get Friend Share Details

```
GET /api/v1/friend-shares/{shareId}
```

**Authentication**: Bearer Token

**Path Parameters**:

| Parameter | Type   | Description     |
| --------- | ------ | --------------- |
| shareId   | string | Friend share ID |

---

### 16.5 Mark Friend Share as Read

```
PUT /api/v1/friend-shares/{shareId}/read-status
```

**Authentication**: Bearer Token

---

### 16.6 Cancel Friend Share

```
DELETE /api/v1/friend-shares/{shareId}
```

**Authentication**: Bearer Token

---

### 16.7 Get Unread Friend Shares Count

```
GET /api/v1/friend-shares/unread-count
```

**Authentication**: Bearer Token

**Response**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": 5
}
```

---


## 17. Quota Module

Base Path: `/api/v1/files` (user) and `/api/v1/admin/quota` (admin)

### 17.1 Get Current Quota Status

Query the current user's storage and file count quota status.

```
GET /api/v1/files/quota
```

**Authentication**: Bearer Token

**Response (QuotaStatusVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "tenantId": 1,
    "userId": 100,
    "enforcementMode": "SHADOW",
    "userUsedStorageBytes": 52428800,
    "userMaxStorageBytes": 1073741824,
    "userUsedFileCount": 15,
    "userMaxFileCount": 1000,
    "tenantUsedStorageBytes": 524288000,
    "tenantMaxStorageBytes": 10737418240,
    "tenantUsedFileCount": 150,
    "tenantMaxFileCount": 10000
  }
}
```

**Response Fields**:

| Field                  | Type   | Description                                        |
| ---------------------- | ------ | -------------------------------------------------- |
| tenantId               | long   | Tenant ID                                          |
| userId                 | long   | User ID                                            |
| enforcementMode        | string | Quota enforcement mode: `SHADOW` or `ENFORCE`      |
| userUsedStorageBytes   | long   | User's used storage in bytes                       |
| userMaxStorageBytes    | long   | User's storage quota limit in bytes                |
| userUsedFileCount      | long   | User's current file count                          |
| userMaxFileCount       | long   | User's file count quota limit                      |
| tenantUsedStorageBytes | long   | Tenant's total used storage in bytes               |
| tenantMaxStorageBytes  | long   | Tenant's storage quota limit in bytes              |
| tenantUsedFileCount    | long   | Tenant's total file count                          |
| tenantMaxFileCount     | long   | Tenant's file count quota limit                    |

> **Enforcement Modes**: In `SHADOW` mode, quota violations are logged but uploads proceed normally. In `ENFORCE` mode, uploads exceeding quota are rejected with error code `50013 QUOTA_EXCEEDED`.

---

### 17.2 Upsert Quota Rollout Audit Record (Admin)

Write or update a quota rollout audit record for governance tracking during gradual quota enforcement rollout.
The target tenant is always resolved from the authenticated tenant context. Request-body `tenantId` is optional; when present it must match the current tenant and is used only as a request consistency guard.

```
POST /api/v1/admin/quota/rollout/audits
```

**Authentication**: Bearer Token + Admin role (`@PreAuthorize("isAdmin()")`)

**Request Body (QuotaRolloutAuditUpsertVO)**:

```json
{
  "batchId": "batch-2026-02-01",
  "tenantId": 1,
  "observationStartTime": "2026-02-01T00:00:00",
  "observationEndTime": "2026-02-07T23:59:59",
  "sampledRequestCount": 5000,
  "exceededRequestCount": 120,
  "falsePositiveCount": 3,
  "rollbackDecision": "KEEP_ENFORCE",
  "rollbackReason": null,
  "evidenceLink": "https://internal.example.com/ticket/123"
}
```

| Field                 | Type     | Required | Validation                  | Description                                         |
| --------------------- | -------- | -------- | --------------------------- | --------------------------------------------------- |
| batchId               | string   | Yes      | max 64 chars                | Rollout batch identifier                            |
| tenantId              | long     | No       | positive; must match current tenant when present | Optional consistency guard; current tenant is authoritative |
| observationStartTime  | datetime | Yes      |                             | Observation window start                            |
| observationEndTime    | datetime | Yes      |                             | Observation window end                              |
| sampledRequestCount   | long     | Yes      | ≥0                          | Total sampled requests during observation           |
| exceededRequestCount  | long     | Yes      | ≥0                          | Requests that exceeded quota                        |
| falsePositiveCount    | long     | Yes      | ≥0                          | False positive count                                |
| rollbackDecision      | string   | Yes      | max 32 chars                | Decision: `KEEP_ENFORCE`, `FORCE_SHADOW`, or `EXTEND_OBSERVATION` |
| rollbackReason        | string   | No       | max 255 chars               | Reason for rollback or observation extension         |
| evidenceLink          | string   | No       | max 512 chars               | Link to supporting evidence (ticket/doc/CI)          |

**Response (QuotaRolloutAuditVO)**:

```json
{
  "code": 200,
  "message": "操作成功",
  "data": {
    "id": 1,
    "batchId": "batch-2026-02-01",
    "tenantId": 1,
    "observationStartTime": "2026-02-01T00:00:00",
    "observationEndTime": "2026-02-07T23:59:59",
    "sampledRequestCount": 5000,
    "exceededRequestCount": 120,
    "falsePositiveCount": 3,
    "falsePositiveRate": 0.025,
    "rollbackDecision": "KEEP_ENFORCE",
    "rollbackReason": null,
    "evidenceLink": "https://internal.example.com/ticket/123",
    "operatorName": "admin",
    "createTime": "2026-02-08T10:00:00",
    "updateTime": "2026-02-08T10:00:00"
  }
}
```

---

### 17.3 Query Quota Rollout Audit Records (Admin)

Query audit records for the current tenant and rollout batch.

```
GET /api/v1/admin/quota/rollout/audits
```

**Authentication**: Bearer Token + Admin role (`@PreAuthorize("isAdmin()")`)

**Query Parameters**:

| Parameter | Type   | Required | Description       |
| --------- | ------ | -------- | ----------------- |
| batchId   | string | Yes      | Rollout batch ID  |

**Response (QuotaRolloutAuditVO)**: Same structure as 17.2 response.

---


## 18. Integrity Alerts Module (Admin)

Base Path: `/api/v1/admin/integrity-alerts`

Storage integrity alerts are generated by the periodic integrity check that verifies S3 file existence and DB-to-chain hash consistency.

### 18.1 List Integrity Alerts

Query integrity alerts with pagination and optional filtering.

```
GET /api/v1/admin/integrity-alerts
```

**Authentication**: Bearer Token + Admin role

**Query Parameters**:

| Parameter | Type   | Required | Description                                      |
| --------- | ------ | -------- | ------------------------------------------------ |
| pageNum   | int    | No       | Page number (default 1)                          |
| pageSize  | int    | No       | Items per page (default 20)                      |
| status    | string | No       | Filter by status: `OPEN`, `ACKNOWLEDGED`, `RESOLVED` |
| alertType | string | No       | Filter by alert type: `S3_MISSING`, `HASH_MISMATCH` |

---

### 18.2 Trigger Manual Integrity Check

Manually trigger an integrity check outside the scheduled window.

```
POST /api/v1/admin/integrity-alerts/check
```

**Authentication**: Bearer Token + Admin role

---

### 18.3 Acknowledge an Alert

Mark an alert as acknowledged by an admin.

```
PUT /api/v1/admin/integrity-alerts/{id}/acknowledge
```

**Authentication**: Bearer Token + Admin role

---

### 18.4 Resolve an Alert

Resolve an alert with an optional resolution note.

```
PUT /api/v1/admin/integrity-alerts/{id}/resolve
```

**Authentication**: Bearer Token + Admin role

---


## 19. Attestation Batch Production Module (Admin)

Base Path: `/api/v1/admin/attestation-batches/production`

Production admission is feature-flagged and disabled by default. Both operations require the admin role and derive the tenant from the authenticated request; neither endpoint accepts a tenant parameter.

### 19.1 Trigger a Bounded Production Run

Force one run for the current tenant. Force bypasses the size/time flush threshold, but the configured seed, batch-size, and per-run limits remain enforced. When the feature is disabled, the response has `enabled=false` and no candidate or batch state is read or changed.

```
POST /api/v1/admin/attestation-batches/production/trigger
```

**Authentication**: Bearer Token + Admin role (`@PreAuthorize("isAdmin()")`)

**Response data**: `enabled`, `force`, candidate admission/claim/dead-letter counters, recovered/created/completed/retrying/manual-review batch counters, `thresholdDeferred`, and externally encoded `batchIds`.

---

### 19.2 Get Production Status

Read the effective flush limits, persistent candidate backlog by state, oldest ready timestamp, and count of due chain-submission batches for the current tenant.

```
GET /api/v1/admin/attestation-batches/production/status
```

**Authentication**: Bearer Token + Admin role (`@PreAuthorize("isAdmin()")`)

**Response data**: `enabled`, `minBatchSize`, `maxBatchSize`, `maxWaitSeconds`, `seedLimit`, `maxBatchesPerRun`, `readyCandidates`, `claimedCandidates`, `batchedCandidates`, `deadLetterCandidates`, `oldestReadyAt`, and `dueBatches`.

---


## 20. Manifest Backfill Governance Module (Admin)

Base Path: `/api/v1/admin/manifest-backfill-runs`

**Authentication**: Bearer Token + Admin role (`isAdmin()`). Every run, item, census, and sweep mark is tenant-isolated. API responses expose external IDs and withhold raw evidence payloads and claim tokens.

### 20.1 Create a Governance Run

```text
POST /api/v1/admin/manifest-backfill-runs
```

```json
{
  "mode": "SCAN",
  "snapshotRunId": null
}
```

Modes are `SCAN`, `DRY_RUN`, and `APPLY`. `SCAN` creates the frozen source snapshot. `DRY_RUN` and `APPLY` require the external `snapshotRunId` of that scan. The server rejects unknown modes and snapshot drift. Creating an `APPLY` run does not bypass the independent `apply-enabled=false` safety gate.

Run states are `PLANNED`, `SCANNING`, `SNAPSHOT_READY`, `APPLYING`, `PAUSED`, `COMPLETED`, and `FAILED`. The response includes external `id`/`snapshotRunId`, mode, state, snapshot version/digest, bounded counters, last error class, and timestamps.

### 20.2 Inspect Runs and Items

```text
GET /api/v1/admin/manifest-backfill-runs?limit=50
GET /api/v1/admin/manifest-backfill-runs/{runId}
GET /api/v1/admin/manifest-backfill-runs/{runId}/items?cursor=&status=&classification=&reason=&limit=50
```

Run history is newest-first and bounded. Item listing is cursor-based; `limit` is capped at 100. An item returns classification, reason code, retry eligibility, explicit `legacyDownloadAllowed`, evidence digest, resulting manifest ID, attempt count, next retry, and error class. Raw storage evidence is not returned.

Classifications are `ALREADY_MANIFEST`, `BACKFILLABLE`, `REUPLOAD_REQUIRED`, `UNRECOVERABLE`, `FAILED`, and `IGNORED`. Item states are `PENDING`, `RUNNING`, `BACKFILLED`, `REUPLOAD_REQUIRED`, `UNRECOVERABLE`, `FAILED`, and `IGNORED`.

### 20.3 Pause, Resume, and Retry

```text
POST /api/v1/admin/manifest-backfill-runs/{runId}/pause
POST /api/v1/admin/manifest-backfill-runs/{runId}/resume
POST /api/v1/admin/manifest-backfill-runs/{runId}/items/{itemId}/retry
```

Pause takes effect at a durable keyset or claim boundary. Resume continues the same snapshot/cursor. Retry only requeues an eligible failed item under the same run; each item has at most three processing attempts.

### 20.4 Reference Census and Sweep Mark

```text
POST /api/v1/admin/manifest-backfill-runs/reference-census
POST /api/v1/admin/manifest-backfill-runs/reference-sweep/marks
```

Sweep mark request:

```json
{
  "storagePath": "tenant/1/chunk/...",
  "cipherHash": "sha256:..."
}
```

The census seals a digest plus known-reference and unknown-hold counts. Marking is independently feature-gated and records the exact object identity, census, reason, and `protectionUntil`. Mark and delete are disabled by default, use separate gates, and retain a 30-day default protection window. A mark is not proof that deletion has run.

Operational defaults: backfill worker enabled, apply disabled, run lease 300 seconds, worker delay 5 seconds; sweep mark/delete disabled, batch 20 (hard cap 100), lease 120 seconds (minimum 30), and worker delay 60 seconds.

---

## 21. Controller-Aligned Endpoint Checklist

> This checklist is the P1 governance baseline. All endpoints use REST-style paths.

### 21.1 Current Primary REST Endpoints

- `GET /api/v1/auth/capabilities`
- `POST /api/v1/auth/login` (Spring Security managed endpoint)
- `POST /api/v1/auth/logout` (Spring Security managed endpoint)
- `POST /api/v1/auth/verification-codes`
- `POST /api/v1/auth/password-resets/confirm`
- `PUT /api/v1/auth/password-resets`
- `POST /api/v1/auth/tokens/refresh`
- `POST /api/v1/auth/tokens/sse`
- `PUT /api/v1/users/email`
- `PUT /api/v1/users/password`
- `GET /api/v1/files`
- `GET /api/v1/files/hash/{fileHash}`
- `GET /api/v1/files/{id}`
- `GET /api/v1/files/{id}/proof-bundle`
- `GET /api/v1/files/attestation-leaves/{leafId}/proof-bundle`
- `GET /api/v1/files/hash/{fileHash}/download-metadata`
- `GET /api/v1/files/hash/{fileHash}/addresses`
- `GET /api/v1/files/hash/{fileHash}/chunks`
- `GET /api/v1/files/hash/{fileHash}/decrypt-info`
- `POST /api/v1/files/key-grants/consume`
- `GET /api/v1/files/stats`
- `GET /api/v1/files/shares`
- `GET /api/v1/files/{id}/provenance`
- `GET /api/v1/transactions/{transactionHash}`
- `GET /api/v1/upload-sessions/policy`
- `POST /api/v1/upload-sessions`
- `POST /api/v1/upload-sessions/direct`
- `PUT /api/v1/upload-sessions/{clientId}/chunks/{chunkNumber}`
- `POST /api/v1/upload-sessions/{clientId}/complete`
- `POST /api/v1/upload-sessions/{clientId}/direct/complete`
- `POST /api/v1/upload-sessions/{clientId}/pause`
- `POST /api/v1/upload-sessions/{clientId}/resume`
- `DELETE /api/v1/upload-sessions/{clientId}`
- `DELETE /api/v1/upload-sessions/{clientId}/direct`
- `GET /api/v1/upload-sessions/{clientId}`
- `GET /api/v1/upload-sessions/{clientId}/progress`
- `POST /api/v1/shares`
- `PATCH /api/v1/shares/{shareCode}`
- `GET /api/v1/shares/{shareCode}/info`
- `GET /api/v1/shares/{shareCode}/files`
- `POST /api/v1/shares/{shareCode}/files/save`
- `POST /api/v1/public/key-grants/consume`
- `DELETE /api/v1/files/share/{shareCode}`
- `GET /api/v1/shares/{shareCode}/files/{fileHash}/chunks`
- `GET /api/v1/shares/{shareCode}/files/{fileHash}/decrypt-info`
- `GET /api/v1/shares/{shareCode}/files/{fileHash}/download-metadata`
- `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/chunks`
- `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/decrypt-info`
- `GET /api/v1/public/shares/{shareCode}/files/{fileHash}/download-metadata`
- `POST /api/v1/files/download-batches/report`
- `GET /api/v1/files/quota`
- `POST /api/v1/admin/quota/rollout/audits`
- `GET /api/v1/admin/quota/rollout/audits`
- `POST /api/v1/admin/attestation-batches/production/trigger`
- `GET /api/v1/admin/attestation-batches/production/status`
- `POST /api/v1/admin/manifest-backfill-runs`
- `GET /api/v1/admin/manifest-backfill-runs`
- `GET /api/v1/admin/manifest-backfill-runs/{runId}`
- `GET /api/v1/admin/manifest-backfill-runs/{runId}/items`
- `POST /api/v1/admin/manifest-backfill-runs/{runId}/pause`
- `POST /api/v1/admin/manifest-backfill-runs/{runId}/resume`
- `POST /api/v1/admin/manifest-backfill-runs/{runId}/items/{itemId}/retry`
- `POST /api/v1/admin/manifest-backfill-runs/reference-census`
- `POST /api/v1/admin/manifest-backfill-runs/reference-sweep/marks`
- `POST /api/v1/messages`
- `PUT /api/v1/conversations/{id}/read-status`
- `PUT /api/v1/announcements/{id}/read-status`
- `PUT /api/v1/announcements/read-status`
- `GET /api/v1/tickets/unread-count`
- `GET /api/v1/admin/announcements`
- `GET /api/v1/admin/tickets`
- `PUT /api/v1/admin/tickets/{ticketId}/assignee`
- `PUT /api/v1/admin/tickets/{ticketId}/status`
- `GET /api/v1/admin/tickets/pending-count`
- `POST /api/v1/admin/files/{id}/key-envelopes/rotate`
- `PUT /api/v1/friends/requests/{requestId}/status`
- `PUT /api/v1/friend-shares/{shareId}/read-status`
- `GET /api/v1/system/permissions`
- `POST /api/v1/system/roles/{role}/permissions`
- `DELETE /api/v1/system/roles/{role}/permissions/{permissionCode}`
- `GET /api/v1/system/audit/logs`
- `POST /api/v1/system/audit/logs/query`
- `POST /api/v1/system/audit/logs/backups`
- `POST /api/v1/system/audit/anomalies/check`

### 21.2 SSE Handshake and Event Types

SSE short-lived token flow:

1. `POST /api/v1/auth/tokens/sse` with JWT
2. `GET /api/v1/sse/connect?token=<sseToken>&x-tenant-id=<tenantHint>`

Current event types include:

- `connected`
- `heartbeat`
- `message-received`
- `file-record-success`
- `file-record-failed`
- `announcement-published`
- `ticket-updated`
- `badge-update`
- `friend-request`
- `friend-accepted`
- `friend-share`
- `audit-alert`
- `integrity-alert`


## 22. Platform Control Plane

These endpoints require an enabled `platform_admin` identity, `scope=platform`, and `X-Tenant-ID: 0`. The target tenant is an explicit typed path/query identifier. Legacy tenant-zero administrators and tenant-managed `platform:` permission rows do not confer platform access.

Every write requires a canonical UUID `Idempotency-Key` and a nonblank `reason` (at most 255 characters). Tenant metadata/status, quota and configuration updates also require `expectedVersion`. Successful mutations return `operationId`, `resourceId` and an optional `version`. Retrying an uncertain request preserves the same key and payload. See [operation and recovery procedures](docs/en/deployment/platform-control-plane.md).

| Method | Endpoint | Description |
|---|---|---|
| GET | `/api/v1/platform/session` | Platform identity and fixed capabilities |
| GET | `/api/v1/platform/overview` | Tenant and user metadata counts |
| GET | `/api/v1/platform/resources/health` | Sanitized shared component status |
| GET | `/api/v1/platform/tenants` | Bounded tenant page |
| POST | `/api/v1/platform/tenants` | Create tenant and initial quota |
| GET | `/api/v1/platform/tenants/{tenantId}` | Safe tenant detail |
| PUT | `/api/v1/platform/tenants/{tenantId}` | Versioned tenant metadata update |
| PUT | `/api/v1/platform/tenants/{tenantId}/status` | Disable or restore a tenant |
| GET | `/api/v1/platform/tenants/{tenantId}/usage` | Tenant usage and audit/attestation counts |
| GET | `/api/v1/platform/tenants/{tenantId}/quota` | Effective quota, source and version |
| PUT | `/api/v1/platform/tenants/{tenantId}/quota` | Versioned quota override |
| GET | `/api/v1/platform/users` | Safe global tenant-user metadata page |
| GET | `/api/v1/platform/tenants/{tenantId}/users` | Target-tenant member page |
| PUT | `/api/v1/platform/tenants/{tenantId}/users/{userId}/role` | Change a tenant member role |
| PUT | `/api/v1/platform/tenants/{tenantId}/users/{userId}/status` | Enable or disable a tenant member |
| POST | `/api/v1/platform/tenants/{tenantId}/users/{userId}/sessions/revoke` | Revoke member sessions |
| GET | `/api/v1/platform/tenants/{tenantId}/invitations` | Safe target-tenant invitations |
| POST | `/api/v1/platform/tenants/{tenantId}/invitations` | Invite a tenant member or first administrator |
| DELETE | `/api/v1/platform/tenants/{tenantId}/invitations/{invitationId}` | Revoke an invitation |
| GET | `/api/v1/platform/configuration` | Code-owned numeric configuration registry |
| GET | `/api/v1/platform/configuration/{key}` | Read one safe configuration entry |
| PUT | `/api/v1/platform/configuration/{key}` | Versioned configuration update |
| GET | `/api/v1/platform/audit` | Platform operation history |
| GET | `/api/v1/platform/audit/{operationId}` | Sanitized durable operation outcome |


## Appendix

### A. Pagination

Standard pagination parameters:

| Parameter | Type | Default | Description             |
| --------- | ---- | ------- | ----------------------- |
| pageNum   | int  | 1       | Page number (1-indexed) |
| pageSize  | int  | 10-20   | Items per page          |

Paginated response structure:

```json
{
  "records": [...],
  "total": 100,
  "size": 10,
  "current": 1,
  "pages": 10
}
```

### B. ID Obfuscation

The API uses external IDs for security:

- **Internal IDs**: Long integers used in database
- **External IDs**: String identifiers used in API requests/responses

All `id` fields in responses are external IDs. Use these when making subsequent requests.

### C. User Roles

| Role    | Description                      |
| ------- | -------------------------------- |
| user    | Standard user                    |
| admin   | Administrator (full access)      |
| monitor | Monitor (read-only admin access) |

### D. File Status

| Value | Status     | Description              |
| ----- | ---------- | ------------------------ |
| 0     | Uploading  | File is being uploaded   |
| 1     | Processing | File is being processed  |
| 2     | Completed  | File ready for use       |
| 3     | Failed     | Upload/processing failed |

### E. Ticket Priority

| Value | Priority | Description     |
| ----- | -------- | --------------- |
| 0     | Low      | Low priority    |
| 1     | Medium   | Normal priority |
| 2     | High     | Urgent          |

### F. Ticket Status

| Value | Status          | Description                |
| ----- | --------------- | -------------------------- |
| 0     | Pending         | Awaiting assignment        |
| 1     | Processing      | Being handled              |
| 2     | Pending Confirm | Awaiting user confirmation |
| 3     | Completed       | Resolved                   |
| 4     | Closed          | Closed by user or admin    |

### G. Announcement Priority

| Value | Priority  | Description              |
| ----- | --------- | ------------------------ |
| 0     | Normal    | Regular announcement     |
| 1     | Important | Highlighted announcement |
| 2     | Urgent    | Critical announcement    |

### H. Announcement Status

| Value | Status    | Description      |
| ----- | --------- | ---------------- |
| 0     | Draft     | Not published    |
| 1     | Published | Visible to users |

### I. Share Access Action Types

| Value | Action   | Description                |
| ----- | -------- | -------------------------- |
| 1     | View     | Viewed share page          |
| 2     | Download | Downloaded file from share |
| 3     | Save     | Saved file to account      |

### J. Admin Share Status

| Value | Status    | Description     |
| ----- | --------- | --------------- |
| 0     | Cancelled | Share cancelled |
| 1     | Active    | Share is valid  |
| 2     | Expired   | Share expired   |

### K. File Provenance

File provenance tracking enables tracing the complete sharing chain of a file:

- **Original file** (`depth=0`): Uploaded directly by the user
- **First share** (`depth=1`): Saved from a share created by the original uploader
- **Reshare** (`depth=2+`): Saved from a share created by someone who also received it via share

The `provenanceChain` array in file details shows the complete path from original uploader to current owner.

### L. Crypto Suite Policy

File key envelopes and legacy JSON proof bundles expose explicit crypto-agility metadata so verifiers and future migration jobs can reject unsupported algorithms deterministically. Signed ZIP v2 uses the separately versioned Ed25519/compact-JWS contract described in Section 4.13.

| Field | Current Supported Value | Description |
| ----- | ----------------------- | ----------- |
| `algorithmSuite` | `RP-AES256-GCM-CHUNK-CHAIN-V1` | RecordPlatform content encryption suite using the current chunk key chain metadata model |
| `signatureSuite` | `UNSIGNED-V1` | Deprecated `proof-bundle.v1.1` JSON issuer suite; signed ZIP v2 uses compact JWS `EdDSA` |
| `kemSuite` | `NONE-V1` | Recipient KEM/key-establishment suite; current share-code envelopes use local wrapping, not public-key KEM |
| `proofSuite` | `RP-MERKLE-SHA256-V1` | Merkle proof construction suite based on SHA-256 leaf/node rules |
| `keyVersion` | Deployment configured integer | Wrapping key version used by envelope encryption |
| `deprecatedAfter` | `null` by default | Optional cutoff after which new metadata using the configured suite set is rejected |

Behavior:

- Upload/envelope creation and proof-bundle export validate configured suite identifiers before persisting or returning metadata.
- Unsupported suite identifiers return `PARAM_ERROR`.
- If `deprecatedAfter` is reached, new envelope/proof metadata creation returns `PARAM_ERROR`.
- Persisted key envelopes must contain `algorithmSuite`, `signatureSuite`, `kemSuite`, and `proofSuite`. Missing persisted suite metadata is treated as corrupt file-key state and causes unwrap/rotation to fail with `FILE_RECORD_ERROR`.
- Proof bundle `verificationPolicy` must contain all four suite fields. Missing or unsupported suite metadata makes offline verification return `UNSUPPORTED_ALGORITHM`.

---

## Changelog

- **v1.5** - Added deterministic Ed25519-signed proof ZIP export, immutable issuance snapshots, public status/versioned-key discovery, and explicit content-hash semantics
- **v1.6** - Added manifest backfill governance, machine-readable missing-manifest errors, reference census/sweep marking, and bounded direct-path operational contracts
- **v1.4** - Added crypto suite policy metadata for key envelopes and proof bundles
- **v1.3** - Added Quota Module (user quota query, admin rollout audit), batch download metrics reporting endpoint, Friend System error codes (60010-60019), storage/system/data/permission error code additions (28 new codes total)
- **v1.2** - Added Friend Module, Friend File Share Module, public share info endpoint, auth token endpoints
- **v1.1** - Added File Admin Module for share audit and file provenance tracking
- **v1.0** - Initial API documentation
