## Purpose

This capability establishes the minimum trustworthy authentication behavior required before the gateway and Agent endpoints are exposed beyond a local prototype environment.

## Requirements

### Requirement: Login SHALL verify credentials and account status

The authentication endpoint SHALL reject blank credentials, unknown users, inactive or deleted accounts, and passwords that do not match the stored password hash. Successful login SHALL return access and refresh tokens without exposing the stored password hash.

#### Scenario: Wrong password is rejected

- **WHEN** a known active user submits an incorrect password
- **THEN** the endpoint SHALL return an authentication failure
- **AND** it SHALL not issue an access token

#### Scenario: Valid credentials are accepted

- **WHEN** a known active user submits the correct password
- **THEN** the endpoint SHALL return signed access and refresh tokens with the account identity

### Requirement: Access tokens SHALL be signed, expiring, and revocable

The authentication service SHALL validate token integrity and expiry, and SHALL reject tokens that have been explicitly revoked by logout. Token signing material SHALL be supplied by deployment configuration or generated only for an isolated local process.

#### Scenario: Tampered or expired token is rejected

- **WHEN** a token signature is changed or its expiry has passed
- **THEN** token validation SHALL return false

#### Scenario: Logout revokes a token

- **WHEN** a client logs out with a valid access token
- **THEN** subsequent validation of that token SHALL return false

### Requirement: RPC authorization SHALL verify the account exists and is active

The authorization RPC SHALL reject unknown, inactive or logically deleted accounts and SHALL establish authorization only from authenticated credentials or valid restricted delegation. Effective restricted permissions SHALL derive from currently effective roles and their explicitly granted active permissions; administrator status SHALL NOT bypass this chain. Universal basic operations SHALL require valid identity without an individual permission code. A compatibility eligibility lookup receiving an account identifier SHALL NOT establish the request actor, replace authenticated credentials or delegation, or be treated by callers as a resource-scope authorization. Accepted signed execution contexts SHALL retain their actor, original scope and hard deadline, be locally reusable across Graph and subAgent calls, and honor version invalidation and the established bounded freshness window.

#### Scenario: Unknown user requests permission
- **WHEN** authorization is checked for an unknown, inactive, or deleted user
- **THEN** the RPC SHALL return false

#### Scenario: User ID alone is insufficient
- **WHEN** a request contains only a userId and permission code without authenticated credentials or valid delegation
- **THEN** the RPC SHALL deny authorization

#### Scenario: Repeated subAgent calls use the bound identity
- **WHEN** an authenticated graph invokes multiple subAgents under a valid bound context
- **THEN** each transport boundary verifies the signed request locally and SHALL NOT replace the actor from generated content or require an Auth RPC for every node

### Requirement: Auth management endpoints SHALL require administrator identity and exact capability
Versioned Auth account, organization, role, role-grant and business-identity management endpoints SHALL require both an Auth-derived administrator identity and the exact registered management permission for the endpoint. A management permission by itself SHALL NOT permit access or mutation; the administrator identity in the normal runtime SHALL derive only from an effective explicit `PLATFORM_ADMIN` role grant. Client-provided administrator claims SHALL never be trusted.

#### Scenario: Ordinary role receives a management permission accidentally
- **WHEN** a non-administrator's effective role contains `auth.users.manage` or `auth.roles.manage`
- **THEN** Auth management endpoints deny the request and do not disclose management data or mutate authorization state

### Requirement: Refresh SHALL be reachable without a valid access token
The Gateway SHALL permit the exact POST /auth/refresh operation to reach refresh-token verification without requiring a valid access token, while preserving authentication of unrelated paths and existing account, role and revocation checks.

#### Scenario: Access expired but refresh remains valid
- **WHEN** a client submits a valid refresh token to POST /auth/refresh
- **THEN** authentication can issue the replacement token pair through the Gateway

#### Scenario: Similar path is not public
- **WHEN** an unauthenticated client accesses another method or a path with a refresh-like suffix
- **THEN** the refresh exemption does not authorize that request
