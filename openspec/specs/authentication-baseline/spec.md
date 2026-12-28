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

授权 RPC SHALL 在建立新外部请求或新业务执行上下文时验证真实凭据或有效受限委托，并核对账号存在、活跃且未删除，再提供包含可信身份和当前受限操作集合的版本化上下文。技术登录、刷新、退出、自身身份不需要业务码；原26项基础业务操作须签入当前有效角色明授的精确操作码，不能仅凭登录或管理员标志取得；所有用户的受限权限均来自当前在效角色已显式授予的有效权限并集。正常运行中的管理员身份只来自在效的显式 `PLATFORM_ADMIN` 角色，不凭历史账号标记、请求声明或角色名称取得全量权限，也不得绕过真实业务状态或个人 Memory owner。仅凭 userId 和权限码的兼容资格查询 MUST NOT 建立请求主体、代替认证或受限委托，或作为业务资源范围许可。已接受签名执行上下文保留原主体、范围与硬截止，可在规定期限和最多 30 秒失效兼容窗口内供 Graph 与 subAgent 本地验签复用，按版本通知和对账失效，而非每节点重查账号；已知失效、硬到期或新入口不能使用旧上下文。

#### Scenario: Unknown user requests permission
- **WHEN** 新授权请求引用未知、停用或已删除用户
- **THEN** RPC拒绝并且不签发新授权上下文

#### Scenario: Existing execution receives account invalidation
- **WHEN** 已接受执行的账号被停用并收到失效通知
- **THEN** 后续受保护动作停止，已完成事实保持；未收到通知的兼容使用不得超过30秒或凭据硬到期

#### Scenario: Legacy user ID is presented without authenticated context
- **WHEN** 普通调用只提供userId和权限码，没有真实凭据或有效受限委托
- **THEN** 不得建立新执行授权，管理员身份也不能由请求声明取得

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

### Requirement: Gateway establishes one trustworthy request authorization

Gateway SHALL 清除客户端伪造身份与授权头，对受保护请求一次向Auth认证并取得签名的请求级身份上下文及完整受限权限集合；技术认证操作可不要求业务码，但原26项基础业务操作不可免检，但下游仍验证签名、audience、期限及请求关联，不再重复解析同一Bearer。公开规则 SHALL 使用路径和HTTP方法精确匹配，精确POST /auth/refresh仍由refresh凭据自身验证；直接服务入口没有可信上下文时必须走独立认证，不信固定marker或内网来源。现有签名、到期、注销撤销语义保持，已接受运行失效采用明确兼容窗口，不把权限快照变成长期登录凭据。

#### Scenario: Forged client authorization headers
- **WHEN** 客户端携带伪造actor或管理员上下文头
- **THEN** Gateway清除并使用真实认证结果，下游不从伪造字段取得身份

#### Scenario: Refresh without a valid access token
- **WHEN** 客户端向精确POST /auth/refresh提交有效refresh凭据而access已过期
- **THEN** 可到达refresh验证；其他方法和相似路径仍按独立规则保护

#### Scenario: Request body or routing is replaced after entry authorization
- **WHEN** Gateway已授权请求的body、HTTP方法、目标路径、query或audience被替换
- **THEN** 下游在解析/执行前核对实际转发请求绑定并拒绝，无业务副作用，不能只验证固定身份头

#### Scenario: Authentication does not imply administrator or restricted permissions
- **WHEN** 有效账号仅有历史管理员标记且没有在效角色，或有多个在效角色的用户调用 login、refresh 或 me
- **THEN** 保留合法账号认证及 Token 签名、到期和撤销验证，不按旧 ADMIN/BROKER 白名单拒绝认证；历史标记不授予管理员身份或受限权限，在效角色仅提供其明确授权的权限

#### Scenario: Logout invalidates running contexts without promising all-device logout
- **WHEN** 用户注销提交token而其他设备仍有有效access/refresh
- **THEN** 提交token被吊销且该用户旧运行上下文失效，其他有效token仍可重新认证建立新上下文；重复同注销不重复递增失效版本

#### Scenario: One request crosses Gateway into Supervisor
- **WHEN** 正常受保护请求已由Gateway取得Auth授权上下文
- **THEN** Supervisor消费同一可信结果，不再对相同入口凭据重复调用resolvePrincipal
