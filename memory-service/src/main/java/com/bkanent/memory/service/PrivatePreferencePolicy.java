package com.bkanent.memory.service;

import com.bkanent.common.rag.MemoryRagRecordType;
import com.bkanent.common.rag.RagFailurePolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;

/** 仅候选环境可在部署时切换许可故障试验，用户请求不能指定策略。 */
@Component
@Profile("t05-live-candidate & !local")
final class PrivatePreferencePolicy {
    private final RagFailurePolicy policy;

    PrivatePreferencePolicy(@Value("${T05_PRIVATE_PREFERENCE_POLICY:STRICT}") String configured) {
        this.policy = RagFailurePolicy.valueOf(configured);
    }

    RagFailurePolicy select(String space, MemoryRagRecordType type, String matterId, List<String> grants, String purpose) {
        return type == MemoryRagRecordType.PREFERENCE_HISTORY
                && "memory.v2.preference-history.marketing.marketing-agent".equals(space)
                && "preference-history-search".equals(purpose) && matterId == null && grants != null && grants.isEmpty()
                ? policy : RagFailurePolicy.STRICT;
    }
}
