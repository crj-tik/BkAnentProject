package com.bkanent.common.authz;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** 业务操作仅由角色显式授予，技术会话不使用业务权限目录。 */
public final class AuthzOperationPolicy {
    private static final Set<String> FORMER_BASELINE_OPERATIONS = Set.of(
            "agent.chat.use",
            "agent.workflow.read",
            "agent.workflow.artifact.read",
            "listing.read",
            "listing.create",
            "listing.update.own",
            "customer.read",
            "customer.create",
            "customer.update.own",
            "customer.follow.read.own",
            "customer.follow.write.own",
            "customer.favorite.read.own",
            "customer.favorite.write.own",
            "customer.match.own",
            "compare.report.create",
            "compare.report.read.own",
            "media.task.read.own",
            "notification.message.read.own",
            "notification.message.mark-read.own",
            "interview.initiate",
            "interview.read",
            "interview.respond",
            "interview.end",
            "memory.read",
            "memory.write",
            "memory.search");

    private AuthzOperationPolicy() { }

    /** 仅用于核对历史迁移，名单本身不授予任何权限。 */
    public static Set<String> formerBaselineOperations() { return FORMER_BASELINE_OPERATIONS; }
    public static List<String> contextOperations(Collection<String> grants) {
        TreeSet<String> result = new TreeSet<>();
        if (grants != null) for (String code : grants) if (code != null && !code.isBlank()) result.add(code);
        return List.copyOf(result);
    }
    public static List<String> requiredPermissions(Collection<String> operations) { return contextOperations(operations); }
    public static boolean allows(String operation, Collection<String> operations, Collection<String> permissions) {
        return operation != null && operations != null && operations.contains(operation)
                && permissions != null && permissions.contains(operation);
    }
}
