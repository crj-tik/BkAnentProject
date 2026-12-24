package com.bkanent.auth.authorization;

import com.bkanent.auth.service.AuthTokenService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

/** Authenticated administrative entry. Never accepts an actor/admin claim from the request body. */
@Service
@ConditionalOnProperty(prefix = "auth.authorization", name = "enabled", havingValue = "true")
public class RoleAuthorizationManagementService {
    private final AuthTokenService tokens;
    private final AuthorizationRepository repository;
    private final Clock clock;

    @Autowired
    public RoleAuthorizationManagementService(AuthTokenService tokens, AuthorizationRepository repository) {
        this(tokens, repository, Clock.systemUTC());
    }

    public RoleAuthorizationManagementService(AuthTokenService tokens, AuthorizationRepository repository, Clock clock) {
        this.tokens = tokens;
        this.repository = repository;
        this.clock = clock;
    }

    public List<AuthorizationFacts.Permission> catalog(String accessToken) {
        return authenticated(accessToken, "auth.roles.manage", actor -> repository.loadFacts(actor.userId(), clock.instant())
                .orElseThrow().catalog());
    }

    public List<Role> roles(String accessToken) {
        return authenticated(accessToken, "auth.roles.manage", actor -> repository.jdbc().query(
                "SELECT id,role_code,role_name,description,active,assignable,role_type FROM auth_role WHERE deleted=0 ORDER BY id LIMIT 1000",
                (rs, row) -> role(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)==1, rs.getInt(6)==1, rs.getString(7))));
    }

    public ManagementResult createRole(String accessToken, RoleDefinition definition) {
        return authenticated(accessToken, "auth.roles.manage", actor -> {
            validateDefinition(definition);
            rejectPreparedAdministrator(definition.code());
            ensureCatalog(definition.permissionCodes());
            if (repository.jdbc().queryForObject("SELECT COUNT(*) FROM auth_role WHERE role_code=?", Integer.class,
                    definition.code()) != 0) throw error(HttpStatus.CONFLICT, "Role code already exists");
            GeneratedKeyHolder key = new GeneratedKeyHolder();
            var result = repository.mutateRole(-1, "ROLE_CREATED", jdbc -> {
                jdbc.update(connection -> {
                    var statement = connection.prepareStatement("INSERT INTO auth_role(role_code,role_name,description,active,assignable,role_type) VALUES (?,?,?,?,?,?)", new String[]{"id"});
                    statement.setString(1, definition.code()); statement.setString(2, definition.name());
                    statement.setString(3, definition.description()); statement.setInt(4, definition.active()?1:0);
                    statement.setInt(5, definition.assignable()?1:0);
                    statement.setString(6, definition.roleType() == null ? "UNCLASSIFIED" : definition.roleType());
                    return statement;
                }, key);
                replacePermissions(Objects.requireNonNull(key.getKey()).longValue(), definition.permissionCodes());
            });
            long roleId = Objects.requireNonNull(key.getKey()).longValue();
            audit(actor, "ROLE_CREATED", "ROLE", roleId, result);
            return new ManagementResult(roleId, result.eventId(), result.versions(), false);
        });
    }

    public ManagementResult updateRole(String accessToken, long roleId, RoleDefinition definition) {
        return authenticated(accessToken, "auth.roles.manage", actor -> {
            validateDefinition(definition);
            Role existing = requireRole(roleId, false);
            rejectPreparedAdministrator(existing.code());
            if (!existing.code().equals(definition.code())) throw error(HttpStatus.BAD_REQUEST, "Role code is immutable");
            ensureCatalog(definition.permissionCodes());
            var result = repository.mutateRole(roleId, "ROLE_UPDATED", jdbc -> {
                jdbc.update("UPDATE auth_role SET role_name=?,description=?,active=?,assignable=?,role_type=COALESCE(?,role_type),updated_at=CURRENT_TIMESTAMP WHERE id=? AND deleted=0",
                        definition.name(), definition.description(), definition.active()?1:0, definition.assignable()?1:0, definition.roleType(), roleId);
                replacePermissions(roleId, definition.permissionCodes());
            });
            audit(actor, "ROLE_UPDATED", "ROLE", roleId, result);
            return new ManagementResult(roleId, result.eventId(), result.versions(), false);
        });
    }

    public ManagementResult deleteRole(String accessToken, long roleId) {
        return authenticated(accessToken, "auth.roles.manage", actor -> {
            rejectPreparedAdministrator(requireRole(roleId, false).code());
            var result = repository.mutateRole(roleId, "ROLE_DELETED", jdbc -> jdbc.update(
                    "UPDATE auth_role SET active=0,assignable=0,deleted=1,updated_at=CURRENT_TIMESTAMP WHERE id=?", roleId));
            audit(actor, "ROLE_DELETED", "ROLE", roleId, result);
            return new ManagementResult(roleId, result.eventId(), result.versions(), false);
        });
    }

    /** Role classification is descriptive and never confers permissions or an administrator flag. */
    public ManagementResult setRoleType(String accessToken, long roleId, String roleType) {
        return authenticated(accessToken, "auth.roles.manage", actor -> {
            if (roleType == null || !List.of("JOB", "MANAGEMENT", "UNCLASSIFIED").contains(roleType)) {
                throw error(HttpStatus.BAD_REQUEST, "Invalid role type");
            }
            Role existing = requireRole(roleId, false);
            rejectPreparedAdministrator(existing.code());
            if (existing.roleType().equals(roleType)) return new ManagementResult(roleId, null, List.of(), false);
            var result = repository.mutateRole(roleId, "ROLE_TYPE_CHANGED", jdbc -> jdbc.update(
                    "UPDATE auth_role SET role_type=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", roleType, roleId));
            audit(actor, "ROLE_TYPE_CHANGED", "ROLE", roleId, result);
            return new ManagementResult(roleId, result.eventId(), result.versions(), false);
        });
    }

    /** Explicitly approves the permission set for the reserved admin role; no wildcard is synthesized. */
    public ManagementResult updatePreparedAdministratorPermissions(String accessToken, List<String> permissionCodes) {
        final List<String> requested = permissionCodes == null ? null : new java.util.ArrayList<>(permissionCodes);
        return authenticated(accessToken, "auth.roles.manage", actor -> {
            if (!actor.businessAdmin()) throw error(HttpStatus.FORBIDDEN, "Platform administrator required");
            if (requested == null || requested.size() > 500 || !requested.contains("auth.users.manage")) {
                throw error(HttpStatus.BAD_REQUEST, "Administrator role must retain auth.users.manage");
            }
            long roleId = requirePreparedAdministratorRole();
            ensureCatalog(requested);
            if (new TreeSet<>(requested).size() != requested.size()) {
                throw error(HttpStatus.BAD_REQUEST, "Duplicate administrator permission");
            }
            var result = repository.mutateRole(roleId, "PLATFORM_ADMIN_PERMISSIONS_UPDATED", jdbc -> {
                replacePermissions(roleId, requested);
                if (repository.countActiveAdministratorsExcept(0, clock.instant()) == 0) {
                    throw error(HttpStatus.CONFLICT, "At least one active administrator must remain");
                }
            });
            audit(actor, "PLATFORM_ADMIN_PERMISSIONS_UPDATED", "ROLE", roleId, result);
            return new ManagementResult(roleId, result.eventId(), result.versions(), false);
        });
    }

    /** 只有旧管理员逐人对账后才能单向切换；目录与角色从不要求全量相等。 */
    public ManagementResult enableRoleOnlyMode(String accessToken) {
        return authenticated(accessToken, "auth.users.manage", actor -> {
            if (!actor.businessAdmin()) throw error(HttpStatus.FORBIDDEN, "Platform administrator required");
            if (repository.roleOnlyMode()) return new ManagementResult(1, null, List.of(), false);
            int legacyAdmins = repository.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM user_account
                    WHERE business_admin=1 AND deleted=0 AND account_status='ACTIVE'
                    """, Integer.class);
            if (legacyAdmins != 0) {
                throw error(HttpStatus.CONFLICT, "Migrate or revoke every active legacy administrator first");
            }
            requireConfiguredAdministratorPermissions(requirePreparedAdministratorRole());
            if (repository.countActiveAdministratorsExcept(0, clock.instant()) == 0) {
                throw error(HttpStatus.CONFLICT, "At least one active role-based administrator must remain");
            }
            var result = repository.mutateCatalog("AUTHZ_ROLE_ONLY_MODE_ENABLED", jdbc -> {
                if (jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1,updated_at=CURRENT_TIMESTAMP "
                                + "WHERE policy_id=1 AND role_only_mode=0") != 1) {
                    throw error(HttpStatus.CONFLICT, "Authorization mode changed concurrently");
                }
            });
            audit(actor, "AUTHZ_ROLE_ONLY_MODE_ENABLED", "POLICY", 1, result);
            return new ManagementResult(1, result.eventId(), result.versions(), false);
        });
    }

    public List<UserRoleGrant> userRoles(String accessToken, long userId) {
        return authenticated(accessToken, "auth.users.manage", actor -> {
            requireActiveUser(userId);
            return repository.jdbc().query("SELECT role_id,valid_from,valid_until FROM auth_user_role WHERE user_id=? AND active=1 ORDER BY role_id",
                    (rs, row) -> new UserRoleGrant(rs.getLong(1), instant(rs.getTimestamp(2)), instant(rs.getTimestamp(3))), userId);
        });
    }

    public ManagementResult replaceUserRoles(String accessToken, long userId, List<UserRoleGrant> grants) {
        final List<UserRoleGrant> requested = grants == null ? null : new java.util.ArrayList<>(grants);
        return authenticated(accessToken, "auth.users.manage", actor -> {
            requireActiveUser(userId);
            if (hasActivePlatformAdminGrant(userId, clock.instant())) {
                throw error(HttpStatus.CONFLICT, "Platform administrator grants require the dedicated administrator operation");
            }
            if (requested == null || requested.size() > 100) throw error(HttpStatus.BAD_REQUEST, "Invalid grant count");
            var unique = new TreeSet<Long>();
            Instant now = clock.instant();
            for (UserRoleGrant grant : requested) {
                if (grant == null || !unique.add(grant.roleId())) throw error(HttpStatus.BAD_REQUEST, "Duplicate/invalid role");
                rejectPreparedAdministrator(requireRole(grant.roleId(), true).code());
                if (grant.validFrom()!=null && grant.validUntil()!=null && !grant.validFrom().isBefore(grant.validUntil())
                        || grant.validUntil()!=null && !grant.validUntil().isAfter(now)) throw error(HttpStatus.BAD_REQUEST, "Invalid grant interval");
            }
            var result = repository.mutateUsers(List.of(userId), "USER_ROLES_REPLACED", false, jdbc -> {
                jdbc.update("DELETE FROM auth_user_role WHERE user_id=?", userId);
                for (UserRoleGrant grant : requested) jdbc.update("INSERT INTO auth_user_role(user_id,role_id,valid_from,valid_until,active) VALUES (?,?,?,?,1)",
                        userId, grant.roleId(), timestamp(grant.validFrom()), timestamp(grant.validUntil()));
                repository.resetGrantBoundaries(userId, now);
            });
            audit(actor, "USER_ROLES_REPLACED", "USER", userId, result);
            return new ManagementResult(userId, result.eventId(), result.versions(), false);
        });
    }

    public ManagementResult setBusinessAdmin(String accessToken, long userId, boolean enabled) {
        return authenticated(accessToken, "auth.users.manage", actor -> {
            if (repository.roleOnlyMode())
                throw error(HttpStatus.CONFLICT, "Legacy administrator flag is retired; use the administrator role");
            // 兼容维护只允许撤旧标记，不能新增独立账号权限。
            if (!actor.businessAdmin() || !legacyAdministrator(actor.userId()))
                throw error(HttpStatus.FORBIDDEN, "Legacy business administrator required during migration");
            requireExistingUser(userId);
            if (enabled) {
                throw error(HttpStatus.CONFLICT, "New administrators must use the explicit role-based administrator operation");
            }
            if (!enabled && actor.userId()==userId) throw error(HttpStatus.FORBIDDEN, "Cannot revoke own administrator flag");
            if (!legacyAdministrator(userId) && !enabled) {
                throw error(HttpStatus.CONFLICT, "Use the role-based administrator operation");
            }
            var result = repository.mutateUsers(List.of(userId), "BUSINESS_ADMIN_CHANGED", false, jdbc -> {
                jdbc.update("UPDATE user_account SET business_admin=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", enabled?1:0, userId);
                // During migration, revoking the legacy flag must not leave the prepared full-access role behind.
                if (!enabled) {
                    jdbc.update("DELETE FROM auth_user_role WHERE user_id=? AND role_id IN "
                            + "(SELECT id FROM auth_role WHERE role_code='PLATFORM_ADMIN')", userId);
                    repository.resetGrantBoundaries(userId, clock.instant());
                }
                if (repository.countActiveAdministratorsExcept(0, clock.instant()) == 0)
                    throw error(HttpStatus.CONFLICT, "At least one active administrator must remain");
            });
            audit(actor, "BUSINESS_ADMIN_CHANGED", "USER", userId, result);
            return new ManagementResult(userId, result.eventId(), result.versions(), false);
        });
    }

    /** Atomically replaces the legacy global flag with a reserved, explicitly granted role. */
    public ManagementResult setPlatformAdministrator(String accessToken, long userId, boolean enabled) {
        return authenticated(accessToken, "auth.users.manage", actor -> {
            if (!actor.businessAdmin()) throw error(HttpStatus.FORBIDDEN, "Business administrator required");
            if (enabled) requireActiveUser(userId); else requireExistingUser(userId);
            long roleId = requirePreparedAdministratorRole();
            boolean roleGrant = hasActivePlatformAdminGrant(userId, clock.instant());
            boolean legacy = !repository.roleOnlyMode() && legacyAdministrator(userId);
            if (enabled && roleGrant && !legacy || !enabled && !roleGrant && !legacy) {
                return new ManagementResult(userId, null, List.of(), false);
            }
            if (enabled) {
                var rolePermissions = requireConfiguredAdministratorPermissions(roleId);
                if (legacy) requireLegacyAdministratorParity(roleId, userId, roleGrant, rolePermissions);
            } else if (repository.countActiveAdministratorsExcept(userId, clock.instant()) == 0) {
                throw error(HttpStatus.CONFLICT, "At least one active administrator must remain");
            }
            var result = repository.mutateUsers(List.of(userId), enabled
                    ? "PLATFORM_ADMIN_MIGRATED" : "PLATFORM_ADMIN_REVOKED", false, jdbc -> {
                if (enabled) {
                    if (!roleGrant) {
                        // 只有原专用角色授予入口可显式替换未生效的同一条授予；不延长在效授予。
                        jdbc.update("DELETE FROM auth_user_role WHERE user_id=? AND role_id=?", userId, roleId);
                        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,valid_from,valid_until,active) "
                                + "VALUES (?,?,NULL,NULL,1)", userId, roleId);
                    }
                    jdbc.update("UPDATE user_account SET business_admin=0,updated_at=CURRENT_TIMESTAMP WHERE id=?", userId);
                } else {
                    jdbc.update("DELETE FROM auth_user_role WHERE user_id=? AND role_id=?", userId, roleId);
                    jdbc.update("UPDATE user_account SET business_admin=0,updated_at=CURRENT_TIMESTAMP WHERE id=?", userId);
                }
                repository.resetGrantBoundaries(userId, clock.instant());
                if (repository.countActiveAdministratorsExcept(0, clock.instant()) == 0)
                    throw error(HttpStatus.CONFLICT, "At least one active administrator must remain");
            });
            audit(actor, enabled ? "PLATFORM_ADMIN_MIGRATED" : "PLATFORM_ADMIN_REVOKED", "USER", userId, result);
            return new ManagementResult(userId, result.eventId(), result.versions(), false);
        });
    }

    public BusinessIdentityChange setBrokerIdentity(String accessToken, long userId, Long brokerId) {
        return setBrokerIdentity(accessToken, userId, brokerId, null);
    }

    public BusinessIdentityChange setBrokerIdentity(String accessToken, long userId, Long brokerId, String mobile) {
        return authenticated(accessToken, "auth.business-identity.manage", actor -> {
            requireActiveUser(userId);
            if (brokerId != null && brokerId <= 0) throw error(HttpStatus.BAD_REQUEST, "Invalid broker id");
            if (brokerId == null && mobile != null) throw error(HttpStatus.BAD_REQUEST, "解绑不能同时登记手机号");
            List<Long> current = repository.jdbc().queryForList(
                    "SELECT identity_id FROM auth_user_business_identity WHERE user_id=? AND identity_type='BROKER'",
                    Long.class, userId);
            Long oldBrokerId = current.isEmpty() ? null : current.get(0);
            List<String> contacts = repository.jdbc().queryForList(
                    "SELECT mobile_e164 FROM auth_broker_mobile WHERE user_id=?", String.class, userId);
            String oldMobile = contacts.isEmpty() ? null : contacts.get(0);
            if (oldBrokerId == null && oldMobile != null) throw error(HttpStatus.CONFLICT, "经纪身份与联系电话不一致");
            // 新绑定一定有号码；旧身份缺号可保留并补登，更换经纪编号/调店不自动转让号码。
            String nextMobile = brokerId == null ? null : mobile == null ? oldMobile : BrokerMobile.normalize(mobile);
            if (oldBrokerId == null && brokerId != null && nextMobile == null) {
                throw error(HttpStatus.BAD_REQUEST, "新经纪身份须登记手机号");
            }
            boolean identityChanged = !Objects.equals(oldBrokerId, brokerId);
            boolean mobileChanged = !Objects.equals(oldMobile, nextMobile);
            if (!identityChanged && !mobileChanged) {
                return new BusinessIdentityChange(userId, brokerId, null, List.of());
            }
            if (brokerId != null && repository.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM auth_user_business_identity
                    WHERE identity_type='BROKER' AND identity_id=? AND user_id<>?
                    """, Integer.class, brokerId, userId) != 0) {
                throw error(HttpStatus.CONFLICT, "Broker identity is already assigned");
            }
            if (nextMobile != null && repository.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM auth_broker_mobile WHERE mobile_e164=? AND user_id<>?
                    """, Integer.class, nextMobile, userId) != 0) {
                throw error(HttpStatus.CONFLICT, "手机号已登记");
            }
            Instant effectiveAt = clock.instant();
            var previous = repository.snapshot(userId, effectiveAt).orElseThrow();
            Long company = previous.businessIdentities().get(com.bkanent.common.authz.AuthzContract.COMPANY_IDENTITY);
            var result = repository.mutateUsers(List.of(userId),
                    identityChanged ? "BUSINESS_IDENTITY_CHANGED" : "BROKER_MOBILE_CHANGED", false, jdbc -> {
                if (identityChanged) {
                    jdbc.update("DELETE FROM auth_user_business_identity WHERE user_id=? AND identity_type='BROKER'", userId);
                    if (brokerId != null) jdbc.update("""
                            INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id)
                            VALUES (?,'BROKER',?)
                            """, userId, brokerId);
                }
                if (mobileChanged) {
                    // 解绑原子释放当前唯一占用；历史值另存私有历史表，不删除原审计。
                    jdbc.update("DELETE FROM auth_broker_mobile WHERE user_id=?", userId);
                    if (nextMobile != null) {
                        try {
                            jdbc.update("INSERT INTO auth_broker_mobile(user_id,mobile_e164) VALUES (?,?)", userId,nextMobile);
                        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
                            throw error(HttpStatus.CONFLICT, "手机号已登记");
                        }
                    }
                }
            });
            if (identityChanged) {
                if (oldBrokerId != null) auditIdentity(actor, userId, oldBrokerId, "BROKER_IDENTITY_REMOVED", result.eventId());
                if (brokerId != null) auditIdentity(actor, userId, brokerId, "BROKER_IDENTITY_ASSIGNED", result.eventId());
                // 同一次管理事务保存原业务身份事件；旧任职起点不补猜。
                repository.jdbc().update("""
                        INSERT INTO auth_broker_identity_history
                            (event_id,subject_user_id,subject_company_id,operator_user_id,operator_revision,action_code,
                             broker_before,broker_after,revision_before,revision_after,effective_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """, result.eventId(), userId, company, actor.userId(), actor.permissionRevision(),
                        oldBrokerId == null ? "ASSIGN" : brokerId == null ? "REVOKE" : "REPLACE",
                        oldBrokerId, brokerId, previous.permissionRevision(), result.versions().get(0).permissionRevision(),
                        timestamp(effectiveAt));
            }
            if (mobileChanged) {
                String action = oldMobile == null ? "BROKER_MOBILE_REGISTERED"
                        : nextMobile == null ? "BROKER_MOBILE_RELEASED" : "BROKER_MOBILE_CHANGED";
                // 手机号前后值仅在专用私有历史存储；通用审计只记录事件和实际操作者。
                repository.jdbc().update("""
                        INSERT INTO auth_broker_mobile_history(event_id,subject_user_id,operator_user_id,operator_revision,
                            mobile_before,mobile_after,effective_at) VALUES (?,?,?,?,?,?,?)
                        """, result.eventId(), userId, actor.userId(), actor.permissionRevision(), oldMobile,nextMobile,
                        timestamp(effectiveAt));
                repository.jdbc().update("""
                        INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id)
                        VALUES (?,?,?,?,?,?,?)
                        """, UUID.randomUUID().toString(), actor.userId(), actor.permissionRevision(), action, "USER", userId,result.eventId());
            }
            return new BusinessIdentityChange(userId, brokerId, result.eventId(), result.versions());
        });
    }

    public BrokerMobileView brokerMobile(String accessToken, long userId) {
        return authenticated(accessToken, "auth.business-identity.manage", actor -> {
            requireActiveUser(userId);
            var ids=repository.jdbc().queryForList(
                    "SELECT identity_id FROM auth_user_business_identity WHERE user_id=? AND identity_type='BROKER'",Long.class,userId);
            var mobiles=repository.jdbc().queryForList(
                    "SELECT mobile_e164 FROM auth_broker_mobile WHERE user_id=?",String.class,userId);
            if (ids.isEmpty() && !mobiles.isEmpty()) throw error(HttpStatus.CONFLICT, "经纪身份与联系电话不一致");
            return new BrokerMobileView(userId, ids.isEmpty()?null:ids.get(0), mobiles.isEmpty()?null:mobiles.get(0));
        });
    }

    public record BrokerMobileView(long userId, Long brokerId, String mobile) {
        @Override public String toString() { return "BrokerMobileView[redacted]"; }
    }

    public StoreIdentityChange setStoreIdentity(String accessToken, long userId, Long storeId) {
        return authenticated(accessToken, "auth.business-identity.manage", actor -> {
            requireActiveUser(userId);
            if (storeId != null && storeId <= 0) throw error(HttpStatus.BAD_REQUEST, "Invalid store id");
            List<Long> current = repository.jdbc().queryForList(
                    "SELECT store_id FROM auth_user_store_identity WHERE user_id=?", Long.class, userId);
            Long oldStoreId = current.isEmpty() ? null : current.get(0);
            List<Long> organizationStoreIds = repository.jdbc().queryForList("""
                    SELECT o.store_business_id FROM auth_org_membership m
                    JOIN auth_org_unit o ON o.id=m.org_id
                    WHERE m.user_id=? AND m.is_primary=1 AND m.status='ACTIVE'
                      AND o.org_type='STORE' AND o.status='ACTIVE' AND o.store_business_id IS NOT NULL
                      AND (m.valid_until IS NULL OR m.valid_until>?)
                    ORDER BY m.valid_from
                    """, Long.class, userId, timestamp(clock.instant()));
            if (!organizationStoreIds.isEmpty()) {
                if (storeId == null && oldStoreId == null
                        || storeId != null && organizationStoreIds.size() == 1
                        && organizationStoreIds.get(0).equals(storeId)) {
                    return new StoreIdentityChange(userId, storeId, null, List.of());
                }
                throw error(HttpStatus.CONFLICT, "Store scope is derived from organization membership");
            }
            if (Objects.equals(oldStoreId, storeId)) return new StoreIdentityChange(userId, storeId, null, List.of());
            var result = repository.mutateUsers(List.of(userId), "STORE_IDENTITY_CHANGED", false, jdbc -> {
                jdbc.update("DELETE FROM auth_user_store_identity WHERE user_id=?", userId);
                if (storeId != null) jdbc.update("INSERT INTO auth_user_store_identity(user_id,store_id) VALUES (?,?)", userId, storeId);
            });
            if (oldStoreId != null) auditStoreIdentity(actor, oldStoreId, "STORE_IDENTITY_REMOVED", result.eventId());
            if (storeId != null) auditStoreIdentity(actor, storeId, "STORE_IDENTITY_ASSIGNED", result.eventId());
            return new StoreIdentityChange(userId, storeId, result.eventId(), result.versions());
        });
    }

    public List<BusinessIdentity> businessIdentities(String accessToken, long userId) {
        return authenticated(accessToken, "auth.business-identity.manage", actor -> {
            requireActiveUser(userId);
            var identities = new java.util.ArrayList<>(repository.jdbc().query("""
                    SELECT identity_type,identity_id FROM auth_user_business_identity
                    WHERE user_id=? ORDER BY identity_type
                    """, (rs, row) -> new BusinessIdentity(rs.getString(1), rs.getLong(2)), userId));
            repository.jdbc().query("SELECT store_id FROM auth_user_store_identity WHERE user_id=?",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs -> identities.add(new BusinessIdentity("STORE", rs.getLong(1))), userId);
            return List.copyOf(identities);
        });
    }

    private void auditStoreIdentity(EffectivePermissionService.Snapshot actor, long storeId, String action, String eventId) {
        repository.jdbc().update("""
                INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id)
                VALUES (?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), actor.userId(), actor.permissionRevision(), action, "STORE", storeId, eventId);
    }

    private void auditIdentity(EffectivePermissionService.Snapshot actor, long userId, long brokerId,
                               String action, String eventId) {
        repository.jdbc().update("""
                INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id)
                VALUES (?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), actor.userId(), actor.permissionRevision(), action, "BROKER", brokerId, eventId);
    }

    private <T> T authenticated(String accessToken, String permission, Function<EffectivePermissionService.Snapshot,T> work) {
        authenticate(accessToken, permission);
        return repository.withWriterLock(() -> work.apply(authenticate(accessToken, permission)));
    }

    private EffectivePermissionService.Snapshot authenticate(String accessToken, String permission) {
        var principal = tokens.parse(accessToken);
        if (principal==null || !"access".equals(principal.tokenType())) throw error(HttpStatus.UNAUTHORIZED, "Valid access token required");
        var snapshot = repository.snapshot(principal.userId(), clock.instant()).orElseThrow(() -> error(HttpStatus.UNAUTHORIZED, "Unknown authorization state"));
        if (!"ACTIVE".equals(snapshot.status())) throw error(HttpStatus.UNAUTHORIZED, "Inactive user");
        Instant now = clock.instant();
        if (!snapshot.businessAdmin() || !snapshot.hasPermission(permission, now))
            throw error(HttpStatus.FORBIDDEN, "Platform administrator and management permission required");
        return snapshot;
    }

    private void requireActiveUser(long userId) {
        if (userId<=0 || repository.jdbc().queryForObject("SELECT COUNT(*) FROM user_account WHERE id=? AND deleted=0 AND account_status='ACTIVE'", Integer.class, userId)!=1)
            throw error(HttpStatus.NOT_FOUND, "Active user not found");
    }

    private void requireExistingUser(long userId) {
        if (userId <= 0 || repository.jdbc().queryForObject(
                "SELECT COUNT(*) FROM user_account WHERE id=? AND deleted=0", Integer.class, userId) != 1) {
            throw error(HttpStatus.NOT_FOUND, "User not found");
        }
    }

    private boolean legacyAdministrator(long userId) {
        return repository.jdbc().queryForObject(
                "SELECT COUNT(*) FROM user_account WHERE id=? AND business_admin=1 AND deleted=0 AND account_status='ACTIVE'",
                Integer.class, userId) == 1;
    }

    private boolean hasActivePlatformAdminGrant(long userId, Instant now) {
        return repository.jdbc().queryForObject("""
                SELECT COUNT(*) FROM auth_user_role ur JOIN auth_role r ON r.id=ur.role_id
                WHERE ur.user_id=? AND ur.active=1 AND r.role_code='PLATFORM_ADMIN' AND r.active=1 AND r.deleted=0
                  AND (ur.valid_from IS NULL OR ur.valid_from<=?)
                  AND (ur.valid_until IS NULL OR ur.valid_until>?)
                """, Integer.class, userId, timestamp(now), timestamp(now)) > 0;
    }

    private long requirePreparedAdministratorRole() {
        var ids = repository.jdbc().queryForList("""
                SELECT id FROM auth_role WHERE role_code='PLATFORM_ADMIN' AND role_type='MANAGEMENT'
                  AND active=1 AND assignable=0 AND deleted=0
                """, Long.class);
        if (ids.size() != 1) throw error(HttpStatus.CONFLICT, "Prepared administrator role is unavailable");
        return ids.get(0);
    }

    private java.util.Set<String> requireConfiguredAdministratorPermissions(long roleId) {
        var configured = new TreeSet<>(repository.jdbc().queryForList("""
                SELECT rp.permission_code FROM auth_role_permission rp
                JOIN auth_permission p ON p.permission_code=rp.permission_code
                WHERE rp.role_id=? AND p.active=1 ORDER BY rp.permission_code
                """, String.class, roleId));
        if (!configured.contains("auth.users.manage"))
            throw error(HttpStatus.CONFLICT, "Administrator role is missing its registered management capability");
        return java.util.Set.copyOf(configured);
    }

    private void requireLegacyAdministratorParity(long roleId, long userId, boolean roleGrant,
                                                  java.util.Set<String> rolePermissions) {
        Instant now = clock.instant();
        var facts = repository.loadFacts(userId, now)
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "Active user not found"));
        var calculator = new EffectivePermissionService();
        var before = calculator.calculate(facts, now);
        var grants = new java.util.ArrayList<>(facts.grants());
        if (!roleGrant) {
            // 不把其他具名角色有时限的专项转成共享管理员的永久授权。
            if (rolePermissions.stream().anyMatch(EffectivePermissionService::requiresExplicitGrant))
                throw error(HttpStatus.CONFLICT, "Do not migrate an explicit specialty into the shared administrator role");
            grants.add(new AuthorizationFacts.RoleGrant(roleId, "PLATFORM_ADMIN", true, false,
                    true, null, null, rolePermissions));
        }
        var shadow = calculator.roleProjection(new AuthorizationFacts(facts.user(), facts.catalog(), grants,
                facts.businessIdentities(), true, facts.organizationIdentityDeadline()), now);
        if (!shadow.platformAdministrator() || !before.permissions().equals(shadow.permissions()))
            throw error(HttpStatus.CONFLICT, "Explicit administrator role changes the legacy effective permission set");
    }

    private Role requireRole(long roleId, boolean assignable) {
        List<Role> roles = repository.jdbc().query("SELECT id,role_code,role_name,description,active,assignable,role_type FROM auth_role WHERE id=? AND deleted=0",
                (rs,row) -> role(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5)==1,rs.getInt(6)==1,rs.getString(7)), roleId);
        if (roles.isEmpty()) throw error(HttpStatus.NOT_FOUND, "Role not found");
        Role role = roles.get(0);
        if (assignable && (!role.active() || !role.assignable())) throw error(HttpStatus.BAD_REQUEST, "Role not assignable");
        return role;
    }

    private Role role(long id, String code, String name, String description, boolean active, boolean assignable, String roleType) {
        return new Role(id,code,name,description,active,assignable,repository.jdbc().queryForList(
                "SELECT permission_code FROM auth_role_permission WHERE role_id=? ORDER BY permission_code", String.class,id), roleType);
    }

    private void validateDefinition(RoleDefinition role) {
        if (role==null || role.code()==null || !role.code().matches("[A-Z][A-Z0-9_]{0,31}")
                || role.name()==null || role.name().isBlank() || role.name().length()>64
                || role.description()!=null && role.description().length()>255
                || role.roleType()!=null && !List.of("JOB", "MANAGEMENT", "UNCLASSIFIED").contains(role.roleType())
                || role.permissionCodes()==null || role.permissionCodes().size()>500) throw error(HttpStatus.BAD_REQUEST, "Invalid role definition");
    }

    private void ensureCatalog(List<String> codes) {
        TreeSet<String> unique = new TreeSet<>();
        for (String code : codes) {
            if (code==null || !unique.add(code) || !code.matches("[a-z0-9][a-z0-9._-]{0,159}")
                    || repository.jdbc().queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=? AND active=1", Integer.class,code)!=1)
                throw error(HttpStatus.BAD_REQUEST, "Permission is not registered and active");
        }
    }

    private void replacePermissions(long roleId, List<String> codes) {
        JdbcTemplate jdbc = repository.jdbc();
        jdbc.update("DELETE FROM auth_role_permission WHERE role_id=?",roleId);
        for (String code : codes) jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES (?,?)",roleId,code);
    }

    private void audit(EffectivePermissionService.Snapshot actor, String action, String type, long target,
                       AuthorizationRepository.MutationResult result) {
        repository.jdbc().update("INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id) VALUES (?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),actor.userId(),actor.permissionRevision(),action,type,target,result.eventId());
    }

    private static ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status,reason); }
    private static void rejectPreparedAdministrator(String code) {
        if ("PLATFORM_ADMIN".equals(code)) {
            throw error(HttpStatus.FORBIDDEN, "Prepared administrator role requires controlled migration");
        }
    }
    private static Instant instant(Timestamp timestamp) { return timestamp==null?null:timestamp.toInstant(); }
    private static Timestamp timestamp(Instant instant) { return instant==null?null:Timestamp.from(instant); }

    public record RoleDefinition(String code,String name,String description,boolean active,boolean assignable,List<String> permissionCodes,String roleType) {
        public RoleDefinition {
            permissionCodes = permissionCodes == null ? null : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(permissionCodes));
        }
        public RoleDefinition(String code, String name, String description, boolean active, boolean assignable,
                              List<String> permissionCodes) {
            this(code, name, description, active, assignable, permissionCodes, null);
        }
    }
    public record Role(long id,String code,String name,String description,boolean active,boolean assignable,List<String> permissionCodes,String roleType) {
        public Role { permissionCodes = List.copyOf(permissionCodes); }
    }
    public record UserRoleGrant(long roleId,Instant validFrom,Instant validUntil) { }
    public record ManagementResult(long targetId,String eventId,List<AuthorizationRepository.UserVersion> versions,boolean publicationConfirmed) { }
    public record BusinessIdentity(String type, long identityId) { }
    public record StoreIdentityChange(long userId, Long storeId, String eventId,
                                      List<AuthorizationRepository.UserVersion> versions) {
        public StoreIdentityChange { versions = List.copyOf(versions); }
    }
    public record BusinessIdentityChange(long userId, Long brokerId, String eventId,
                                         List<AuthorizationRepository.UserVersion> versions) {
        public BusinessIdentityChange { versions = List.copyOf(versions); }
    }
}
