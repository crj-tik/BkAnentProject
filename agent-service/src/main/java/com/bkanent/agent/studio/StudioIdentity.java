package com.bkanent.agent.studio;

import com.bkanent.agent.security.AgentPrincipalContext;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthenticatedPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;
import org.springframework.http.HttpStatus;

/** Revalidates the current principal before returning private Studio data. */
@Component
@RequestScope
public class StudioIdentity {
    private final AgentPrincipalContext principal;
    private final AuthPermissionRpcService auth;
    private final HttpServletRequest request;

    public StudioIdentity(AgentPrincipalContext principal, AuthPermissionRpcService auth, HttpServletRequest request) {
        this.principal = principal;
        this.auth = auth;
        this.request = request;
    }

    public AuthenticatedPrincipal authenticated() {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7))
            throw new StudioException(HttpStatus.UNAUTHORIZED, "AUTH_401", "请重新登录");
        AuthenticatedPrincipal current = auth.resolvePrincipal(authorization.substring(7).trim());
        if (current == null || current.userId() == null || !principal.userId().equals(String.valueOf(current.userId())))
            throw new StudioException(HttpStatus.UNAUTHORIZED, "AUTH_401", "当前登录状态已失效");
        return current;
    }

    public AuthenticatedPrincipal current() {
        AuthenticatedPrincipal current = authenticated();
        var entry=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        if (entry!=null) entry.requireActor(String.valueOf(current.userId()));
        // 当前请求授予范围和 Auth 的实际角色权限必须同时允许读取本人工作。
        if ((entry!=null && !com.bkanent.common.authz.AuthzOperationPolicy.allows("agent.workflow.read",
                entry.session().context().allowedOperations(),entry.session().snapshot().permissions()))
                || !auth.hasPermission(current.userId(), "agent.workflow.read"))
            throw new StudioException(HttpStatus.FORBIDDEN, "ACTION_NOT_ALLOWED", "当前角色尚未开放此能力");
        return current;
    }

    public boolean can(String code) {
        var actor=authenticated();
        var entry=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        if (entry != null) {
            entry.requireActor(String.valueOf(actor.userId()));
            return com.bkanent.common.authz.AuthzOperationPolicy.allows(code, entry.session().context().allowedOperations(),
                    entry.session().snapshot().permissions());
        }
        return auth.hasPermission(actor.userId(),code);
    }
    public void require(String code) {
        if (!can(code)) throw new StudioException(HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","当前角色未授予此项操作");
    }
    /** V3 仅接收当前 Gateway 验证过的角色授权；禁用 V2 兼容回退不影响原工作台。 */
    public void requireVersionedEntry(){
        var entry=com.bkanent.agent.authorization.AgentAuthorizationScope.current();
        if(entry==null)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","需要当前受权的工作台入口");
        entry.requireActor(principal.userId());
    }
    public String owner() { return String.valueOf(current().userId()); }
    public boolean administrator() { return auth.hasPermission(current().userId(), "auth.users.manage"); }
}
