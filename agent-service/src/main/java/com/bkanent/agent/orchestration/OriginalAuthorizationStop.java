package com.bkanent.agent.orchestration;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.agent.ApprovalRequest;
import com.bkanent.common.authz.*;
import com.bkanent.common.rag.RagException;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 只记录原执行已验证的非凭据事实，用于本人后续状态诊断，不能用于授权或恢复执行。 */
public record OriginalAuthorizationStop(String actorId, String runId, String sessionId,
                                        long permissionRevision, String localState, String errorCode,
                                        List<String> priorPermissionCodes,
                                        String approvalId, Integer approvalVersion, String approvalSubjectHash) {
    public OriginalAuthorizationStop {
        priorPermissionCodes = List.copyOf(priorPermissionCodes);
    }

    public static OriginalAuthorizationStop capture(String actor, String run, String sessionId,
                                                     ApprovalRequest approved, Throwable failure) {
        var entry = AgentAuthorizationScope.current();
        if (entry == null) return null;
        String error = verifiedAuthorizationError(failure);
        if (error == null) return null;
        var authorization = entry.session();
        synchronized (authorization) {
            var state = authorization.state();
            var context = authorization.context();
            var snapshot = authorization.snapshot();
            // 原作用域必须已经实际失效、且同原执行的签名事实完全匹配；不以异常文本推测撤权。
            if (state == AuthorizationLocalState.VALID || !Objects.equals(actor, context.actorId())
                    || !Objects.equals(run, context.runId()) || !Objects.equals(sessionId, context.sessionId())
                    || !Objects.equals(actor, snapshot.actorId())
                    || snapshot.permissionRevision() != context.permissionRevision()) return null;
            var prior = snapshot.permissions().stream()
                    .filter(authorization.allowedOperations()::contains)
                    .filter(code -> !AuthzOperationPolicy.isBaseline(code))
                    .distinct().sorted().toList();
            return new OriginalAuthorizationStop(actor, run, sessionId, snapshot.permissionRevision(),
                    state.name(), error, prior, approved == null ? null : approved.approvalId(),
                    approved == null ? null : approved.subjectVersion(),
                    approved == null ? null : approved.subjectId());
        }
    }

    private static String verifiedAuthorizationError(Throwable failure) {
        Set<String> codes = Set.of("EXPIRED", "CONTEXT_CONFLICT", "AUTHORIZATION_UNAVAILABLE",
                "AUTHENTICATION_EXPIRED", "AUTHENTICATION_REQUIRED", "AUTHENTICATION_FAILED", "PERMISSION_DENIED");
        for (int i = 0; failure != null && i < 6; i++, failure = failure.getCause()) {
            String code = failure instanceof AuthzException authz ? authz.code().name()
                    : failure instanceof RagException rag ? rag.code().name()
                    : failure instanceof com.bkanent.agent.security.AgentRagAuthenticationException auth ? auth.code() : null;
            if (code != null && codes.contains(code)) return code;
        }
        return null;
    }
}
