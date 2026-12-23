package com.bkanent.agent.graph.official;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bkanent.agent.entity.AgentWorkflowApprovalClaimEntity;
import com.bkanent.agent.mapper.AgentWorkflowApprovalClaimMapper;
import com.bkanent.common.agent.ApprovalCallbackRequest;
import com.bkanent.agent.model.distributed.SupervisorTaskResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * Cross-instance claim store. The unique approval id is the serialization
 * point; JVM locks remain only as a local latency optimization.
 */
@Component
public class ApprovalResumeClaimStore {

    private static final String PROCESSING = "PROCESSING";
    private static final String COMPLETED = "COMPLETED";
    private static final String FAILED = "FAILED";

    private final AgentWorkflowApprovalClaimMapper claimMapper;
    private final ObjectMapper objectMapper;

    public ApprovalResumeClaimStore(AgentWorkflowApprovalClaimMapper claimMapper,
                                    ObjectMapper objectMapper) {
        this.claimMapper = claimMapper;
        this.objectMapper = objectMapper;
    }

    public ClaimResult claim(ApprovalCallbackRequest request, String subjectHash, String decisionHash) {
        if (request.approvalVersion() == null || subjectHash == null || !subjectHash.matches("[a-f0-9]{64}")
                || decisionHash == null || !decisionHash.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("verified approval binding required");
        AgentWorkflowApprovalClaimEntity candidate = new AgentWorkflowApprovalClaimEntity();
        candidate.setApprovalId(request.approvalId());
        candidate.setTaskId(request.taskId());
        candidate.setSessionId(request.sessionId());
        candidate.setApprovalVersion(request.approvalVersion());
        candidate.setApprovalSubjectHash(subjectHash);
        candidate.setApprovalDecisionHash(decisionHash);
        candidate.setDecisionStatus(PROCESSING);
        try {
            claimMapper.insert(candidate);
            return ClaimResult.claimed();
        } catch (DataIntegrityViolationException exception) {
            AgentWorkflowApprovalClaimEntity existing = find(request.approvalId());
            if (existing == null) {
                throw new IllegalStateException("Approval callback claim conflicted but cannot be read", exception);
            }
            requireBinding(existing, request, subjectHash, decisionHash);
            if (COMPLETED.equals(existing.getDecisionStatus())) {
                return ClaimResult.replay(readCompleted(existing));
            }
            if (FAILED.equals(existing.getDecisionStatus())) {
                throw new IllegalStateException("Approval callback already failed: "
                        + existing.getErrorMessage());
            }
            throw new IllegalStateException("Approval callback is already being processed");
        }
    }

    public void complete(String approvalId, SupervisorTaskResponse response) {
        AgentWorkflowApprovalClaimEntity entity = new AgentWorkflowApprovalClaimEntity();
        entity.setDecisionStatus(COMPLETED);
        try {
            entity.setResultJson(objectMapper.writeValueAsString(response));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize approval callback result", exception);
        }
        claimMapper.update(entity, new LambdaQueryWrapper<AgentWorkflowApprovalClaimEntity>()
                .eq(AgentWorkflowApprovalClaimEntity::getApprovalId, approvalId)
                .eq(AgentWorkflowApprovalClaimEntity::getDecisionStatus, PROCESSING));
    }

    public void fail(String approvalId, Exception exception) {
        AgentWorkflowApprovalClaimEntity entity = new AgentWorkflowApprovalClaimEntity();
        entity.setDecisionStatus(FAILED);
        entity.setErrorMessage(exception.getMessage());
        claimMapper.update(entity, new LambdaQueryWrapper<AgentWorkflowApprovalClaimEntity>()
                .eq(AgentWorkflowApprovalClaimEntity::getApprovalId, approvalId)
                .eq(AgentWorkflowApprovalClaimEntity::getDecisionStatus, PROCESSING));
    }
    /** Called only by the leased owner after a matching durable graph decision has been recovered. */
    public void completeRecovered(ApprovalCallbackRequest request, String subjectHash, String decisionHash,
                                  SupervisorTaskResponse response) {
        var entity = new AgentWorkflowApprovalClaimEntity();
        entity.setDecisionStatus(COMPLETED);
        try { entity.setResultJson(objectMapper.writeValueAsString(response)); }
        catch (JsonProcessingException exception) { throw new IllegalStateException(exception); }
        claimMapper.update(entity, new LambdaQueryWrapper<AgentWorkflowApprovalClaimEntity>()
                .eq(AgentWorkflowApprovalClaimEntity::getApprovalId, request.approvalId())
                .eq(AgentWorkflowApprovalClaimEntity::getTaskId, request.taskId())
                .eq(AgentWorkflowApprovalClaimEntity::getSessionId, request.sessionId())
                .eq(AgentWorkflowApprovalClaimEntity::getApprovalVersion, request.approvalVersion())
                .eq(AgentWorkflowApprovalClaimEntity::getApprovalSubjectHash, subjectHash)
                .eq(AgentWorkflowApprovalClaimEntity::getApprovalDecisionHash, decisionHash)
                .in(AgentWorkflowApprovalClaimEntity::getDecisionStatus, PROCESSING, FAILED));
    }


    public Binding binding(String approvalId) {
        var entity = find(approvalId);
        return entity == null ? null : new Binding(entity.getTaskId(), entity.getSessionId(),
                entity.getApprovalVersion(), entity.getApprovalSubjectHash(), entity.getApprovalDecisionHash());
    }

    public SupervisorTaskResponse completed(ApprovalCallbackRequest request, String subjectHash, String decisionHash) {
        var entity = find(request.approvalId());
        if (entity == null) return null;
        requireBinding(entity, request, subjectHash, decisionHash);
        return COMPLETED.equals(entity.getDecisionStatus()) ? readCompleted(entity) : null;
    }

    private static void requireBinding(AgentWorkflowApprovalClaimEntity row, ApprovalCallbackRequest request,
                                       String subjectHash, String decisionHash) {
        if (!java.util.Objects.equals(row.getTaskId(), request.taskId())
                || !java.util.Objects.equals(row.getSessionId(), request.sessionId())
                || !java.util.Objects.equals(row.getApprovalVersion(), request.approvalVersion())
                || !subjectHash.equals(row.getApprovalSubjectHash()) || !decisionHash.equals(row.getApprovalDecisionHash()))
            throw new IllegalArgumentException("approval does not match current call or original receipt");
    }

    private SupervisorTaskResponse readCompleted(AgentWorkflowApprovalClaimEntity existing) {
        try {
            if (existing.getResultJson() == null) throw new IllegalStateException("Stored approval callback result is unavailable");
            return objectMapper.readValue(existing.getResultJson(), SupervisorTaskResponse.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored approval callback result is invalid", exception);
        }
    }

    public record Binding(String taskId, String sessionId, Integer version, String subjectHash, String decisionHash) {}

    private AgentWorkflowApprovalClaimEntity find(String approvalId) {
        return claimMapper.selectOne(new LambdaQueryWrapper<AgentWorkflowApprovalClaimEntity>()
                .eq(AgentWorkflowApprovalClaimEntity::getApprovalId, approvalId)
                .last("limit 1"));
    }

    public record ClaimResult(boolean acquired, SupervisorTaskResponse replayedResponse) {
        public static ClaimResult claimed() {
            return new ClaimResult(true, null);
        }

        public static ClaimResult replay(SupervisorTaskResponse response) {
            return new ClaimResult(false, response);
        }
    }
}
