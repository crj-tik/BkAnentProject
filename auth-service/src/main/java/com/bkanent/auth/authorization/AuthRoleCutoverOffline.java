package com.bkanent.auth.authorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import com.bkanent.auth.config.AuthRoleCutoverProcess;

/** 受控制的无监听迁移；仍校验既有管理员令牌、角色/用户管理权限、事务锁和审计。 */
@Component
@Profile(AuthRoleCutoverProcess.PROFILE)
public final class AuthRoleCutoverOffline implements ApplicationRunner {
    private static final int MAX_INPUT = 256 * 1024;
    private final AuthorizationRepository repository;
    private final RoleAuthorizationManagementService management;
    private final ObjectMapper json;

    public AuthRoleCutoverOffline(AuthorizationRepository repository, RoleAuthorizationManagementService management,
                                  ObjectMapper json) {
        this.repository = repository;
        this.management = management;
        this.json = json;
    }

    @Override
    public void run(ApplicationArguments arguments) throws Exception {
        try {
            byte[] raw = System.in.readNBytes(MAX_INPUT + 1);
            if (raw.length == 0 || raw.length > MAX_INPUT)
                throw new IllegalArgumentException("invalid offline input size");
            try {
                Command command = json.readValue(new String(raw, StandardCharsets.UTF_8), Command.class);
                var result = execute(command);
                System.out.println("AUTH_ROLE_CUTOVER_RESULT " + json.writeValueAsString(result));
            } finally {
                java.util.Arrays.fill(raw, (byte) 0);
            }
        } catch (ResponseStatusException failure) {
            // 只输出稳定状态，禁止异常携带 stdin 凭据、原始 JSON 或角色人员详情。
            throw new IllegalStateException("AUTH_ROLE_CUTOVER_REJECTED_" + failure.getStatusCode().value());
        } catch (Exception failure) {
            throw new IllegalStateException("AUTH_ROLE_CUTOVER_OFFLINE_FAILED");
        }
    }

    Map<String, ?> execute(Command command) {
        if (command == null || command.accessToken() == null || command.accessToken().isBlank()
                || !List.of("plan", "apply").contains(command.mode()))
            throw new IllegalArgumentException("invalid offline command");
        if ("plan".equals(command.mode())) return repository.inspectRoleCutover(() -> inspectOrApply(command));
        return repository.withWriterLock(() -> inspectOrApply(command));
    }

    private Map<String, ?> inspectOrApply(Command command) {
        String token = command.accessToken();
        // 读取管理清单与原角色路径使用完全相同的身份/精确权限验证。
        var roles = management.roles(token);
        var prepared = roles.stream().filter(r -> "PLATFORM_ADMIN".equals(r.code())).findFirst().orElseThrow();
        var legacy = repository.jdbc().queryForList("""
                SELECT id FROM user_account WHERE business_admin=1 AND deleted=0 AND account_status='ACTIVE' ORDER BY id
                """, Long.class);
        if (repository.roleOnlyMode())
            return Map.of("roleOnly", true, "alreadyApplied", true);
        var affected = repository.jdbc().queryForList("""
                SELECT u.id FROM user_account u WHERE u.deleted=0 AND u.account_status='ACTIVE'
                   AND (u.business_admin=1 OR EXISTS(SELECT 1 FROM auth_user_role g
                      WHERE g.user_id=u.id AND g.role_id=? AND g.active=1
                        AND (g.valid_from IS NULL OR g.valid_from<=CURRENT_TIMESTAMP)
                        AND (g.valid_until IS NULL OR g.valid_until>CURRENT_TIMESTAMP))) ORDER BY u.id
                """, Long.class, prepared.id());
        var before = snapshots(affected);
        if ("plan".equals(command.mode())) {
            var permissions = new java.util.TreeSet<String>();
            for (Long id : legacy)
                before.get(id).stream().filter(code -> !EffectivePermissionService.requiresExplicitGrant(code)).forEach(permissions::add);
            return Map.of("roleOnly", false, "legacyAdministratorIds", legacy, "effectiveBefore", before,
                    "preparedRolePermissions", prepared.permissionCodes(), "proposedStandingRolePermissions", permissions);
        }
        if (command.legacyAdministratorIds() == null || !legacy.equals(command.legacyAdministratorIds())
                || command.permissionCodes() == null || command.permissionCodes().isEmpty()
                || new java.util.TreeSet<>(command.permissionCodes()).size()!=command.permissionCodes().size())
            throw new IllegalArgumentException("explicit reviewed role scope and exact administrator inventory required");
        if (!new java.util.TreeSet<>(prepared.permissionCodes()).equals(new java.util.TreeSet<>(command.permissionCodes())))
            management.updatePreparedAdministratorPermissions(token, command.permissionCodes());
        for (long id : legacy) management.setPlatformAdministrator(token, id, true);
        var cutover = management.enableRoleOnlyMode(token);
        // 单一写锁内复核全部受影响旧账号和原已显式授予的人，任何得权或失权都让整笔回滚。
        if (!before.equals(snapshots(affected))) throw new IllegalStateException("administrator parity failed");
        return Map.of("roleOnly", true, "administratorCount", affected.size(), "eventId",
                Objects.requireNonNull(cutover.eventId()));
    }

    private Map<Long, List<String>> snapshots(List<Long> ids) {
        var result = new LinkedHashMap<Long, List<String>>();
        var at = Clock.systemUTC().instant();
        for (long id : ids) {
            var snapshot = repository.snapshot(id, at).orElseThrow();
            if (!"ACTIVE".equals(snapshot.status()) || !snapshot.businessAdmin())
                throw new IllegalStateException("administrator source unavailable");
            result.put(id, snapshot.permissions());
        }
        return result;
    }

    public record Command(String mode, String accessToken, List<Long> legacyAdministratorIds,
                          List<String> permissionCodes) {
        @Override public String toString() { return "Command[受限]"; }
    }
}
