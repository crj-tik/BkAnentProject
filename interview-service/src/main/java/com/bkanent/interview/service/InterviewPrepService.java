package com.bkanent.interview.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bkanent.interview.config.InterviewRuntimeProperties;
import com.bkanent.interview.entity.InterviewCaseEntity;
import com.bkanent.interview.entity.InterviewPrepCardEntity;
import com.bkanent.interview.entity.InterviewQuestionEntity;
import com.bkanent.interview.entity.InterviewSessionEntity;
import com.bkanent.interview.engine.AngleLadder;
import com.bkanent.interview.engine.OutlineRouter;
import com.bkanent.interview.engine.Sanitizer;
import com.bkanent.interview.mapper.InterviewCaseMapper;
import com.bkanent.interview.mapper.InterviewPrepCardMapper;
import com.bkanent.interview.mapper.InterviewQuestionMapper;
import com.bkanent.interview.mapper.InterviewSessionMapper;
import com.bkanent.interview.runtime.InterviewSessionStateMachine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.interview.security.InterviewAuthorizationScope;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 开台领域服务：双入口（A2A / 表单 REST）共用同一实现，落齐对齐的
 * 元数据字段，保证 Supervisor 按创建人检索不漏直开场次。
 */
@Service
public class InterviewPrepService {

    private static final Logger log = LoggerFactory.getLogger(InterviewPrepService.class);

    private final InterviewCaseMapper caseMapper;
    private final InterviewPrepCardMapper prepCardMapper;
    private final InterviewQuestionMapper questionMapper;
    private final InterviewSessionMapper sessionMapper;
    private final InterviewParticipantService participantService;
    private final InterviewAuthorizationService authorizationService;
    private final InterviewRuntimeProperties runtimeProperties;
    private final InterviewSessionStateMachine stateMachine;

    public InterviewPrepService(InterviewCaseMapper caseMapper,
                                InterviewPrepCardMapper prepCardMapper,
                                InterviewQuestionMapper questionMapper,
                                InterviewSessionMapper sessionMapper,
                                InterviewParticipantService participantService,
                                InterviewAuthorizationService authorizationService,
                                InterviewRuntimeProperties runtimeProperties,
                                InterviewSessionStateMachine stateMachine) {
        this.caseMapper = caseMapper;
        this.prepCardMapper = prepCardMapper;
        this.questionMapper = questionMapper;
        this.sessionMapper = sessionMapper;
        this.participantService = participantService;
        this.authorizationService = authorizationService;
        this.runtimeProperties = runtimeProperties;
        this.stateMachine = stateMachine;
    }

    /** Trusted case values used only to remove known identity text before model input/archive projection. */
    public List<String> knownPrivateTranscriptValues(Long caseId) {
        InterviewCaseEntity caseEntity = caseId == null ? null : caseMapper.selectById(caseId);
        if (caseEntity == null) return List.of();
        return java.util.stream.Stream.of(caseEntity.getRespondentName(), caseEntity.getCreatorWorkNo())
                .filter(value -> value != null && !value.isBlank()).distinct().toList();
    }

    /**
     * 开台：案例 + 提纲路由 + 访前基础卡 + DRAFT 会话。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> openCase(String scene, String respondentRole, String caseStatus,
                                        String objective, String divisionName, String regionName,
                                        String businessDistrict, Integer referenceMinutes,
                                        String entrySource, String creatorWorkNo) {
        return openCase(scene, respondentRole, caseStatus, objective, divisionName, regionName,
                businessDistrict, referenceMinutes, entrySource, creatorWorkNo, null, null);
    }

    /** New authorization path binds ownership to the verified platform actor, never to workNo. */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> openCase(String scene, String respondentRole, String caseStatus,
                                        String objective, String divisionName, String regionName,
                                        String businessDistrict, Integer referenceMinutes,
                                        String entrySource, String creatorWorkNo,
                                        Long createdByUserId, Long respondentUserId) {
        if ("OWNER_TRADE".equals(entrySource)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        // 新二手客户侧正式访谈必须先校验原成交及正式卖方，普通表单/A2A 不得自报成功。
        if ("SECOND_HAND_PARTY".equals(scene)) throw new IllegalArgumentException("二手正式卖方访谈须使用原成交核验入口");
        return openCaseInternal(scene, respondentRole, caseStatus, objective, divisionName, regionName,
                businessDistrict, referenceMinutes, entrySource, creatorWorkNo, createdByUserId, respondentUserId);
    }

    // 仅原交易核验服务在同一事务内创建正式卖方访谈；目标不是平台 USER。
    Map<String, Object> openOwnerTradeCase(com.bkanent.common.interview.OwnerTradeInterview.Outcome outcome,
                                          String objective, Integer minutes) {
        return openCaseInternal("SECOND_HAND_PARTY", "OWNER",
                outcome == com.bkanent.common.interview.OwnerTradeInterview.Outcome.SUCCESS ? "won" : "lost",
                objective, null, null, null, minutes, "OWNER_TRADE", null, null, null);
    }

    private Map<String,Object> openCaseInternal(String scene, String respondentRole, String caseStatus,
            String objective, String divisionName, String regionName, String businessDistrict,
            Integer referenceMinutes, String entrySource, String creatorWorkNo, Long createdByUserId, Long respondentUserId) {
        authorizationService.requireOperation(InterviewAuthorizationService.INITIATE);
        long authenticatedActor = InterviewAuthorizationScope.requireActorId();
        if (createdByUserId != null && createdByUserId != authenticatedActor) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        createdByUserId = authenticatedActor;
        if (createdByUserId != null && createdByUserId <= 0) {
            throw new IllegalArgumentException("invalid authenticated creator");
        }
        if (respondentUserId != null && respondentUserId <= 0) {
            throw new IllegalArgumentException("invalid selected respondent");
        }
        if (respondentUserId != null && createdByUserId == null) {
            throw new IllegalArgumentException("respondent selection requires an authenticated creator");
        }
        scene = Sanitizer.redactCredentials(scene);
        respondentRole = Sanitizer.redactCredentials(respondentRole);
        caseStatus = Sanitizer.redactCredentials(caseStatus);
        objective = Sanitizer.redactCredentials(objective);
        divisionName = Sanitizer.redactCredentials(divisionName);
        regionName = Sanitizer.redactCredentials(regionName);
        businessDistrict = Sanitizer.redactCredentials(businessDistrict);
        creatorWorkNo = Sanitizer.redactCredentials(creatorWorkNo);
        // The legacy column remains NOT NULL, but it is never an identity or ownership source.
        if (creatorWorkNo == null) creatorWorkNo = "";
        OutlineRouter.RouteResult route = OutlineRouter.route(scene, respondentRole, caseStatus);

        InterviewCaseEntity caseEntity = new InterviewCaseEntity();
        caseEntity.setScene(scene);
        caseEntity.setCaseStatus(caseStatus == null ? "active" : caseStatus);
        caseEntity.setRespondentRole(respondentRole);
        caseEntity.setObjective(objective);
        caseEntity.setDivisionName(divisionName);
        caseEntity.setRegionName(regionName);
        caseEntity.setBusinessDistrict(businessDistrict);
        caseEntity.setNoSuccessPreset(route.noSuccessPreset() ? 1 : 0);
        caseEntity.setCreatorWorkNo(creatorWorkNo);
        caseEntity.setCreatedByUserId(createdByUserId);
        caseMapper.insert(caseEntity);

        InterviewPrepCardEntity prepCard = new InterviewPrepCardEntity();
        prepCard.setCaseId(caseEntity.getId());
        prepCard.setDynamicFields("{}");
        prepCard.setCompleteness("LOW");
        prepCard.setQuestionStrategy("EXPLORE");
        prepCardMapper.insert(prepCard);

        InterviewSessionEntity session = new InterviewSessionEntity();
        session.setCaseId(caseEntity.getId());
        session.setMode("AI_LEAD");
        session.setStatus(InterviewSessionStateMachine.DRAFT);
        session.setVersion(0);
        session.setReferenceMinutes(referenceMinutes);
        session.setEngineType("XIAOZHI");
        session.setEntrySource(entrySource == null ? "A2A" : entrySource);
        session.setCreatorWorkNo(creatorWorkNo);
        session.setCreatedByUserId(createdByUserId);
        session.setClosingLocked(0);
        sessionMapper.insert(session);
        if (createdByUserId != null) {
            participantService.createSessionRelations(session.getId(), createdByUserId, respondentUserId);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("caseId", caseEntity.getId());
        result.put("sessionId", session.getId());
        result.put("entryPath", "/interviews/" + session.getId());
        result.put("credentialClaimPath", "/interviews/" + session.getId() + "/credentials");
        result.put("outlineRoute", route.outlineRoute());
        result.put("noSuccessPreset", route.noSuccessPreset());
        result.put("mustCollectItems", route.mustCollectItems());
        result.put("questionBudget", runtimeProperties.questionBudgetFor(referenceMinutes == null ? 30 : referenceMinutes));
        result.put("entrySource", session.getEntrySource());
        log.info("Interview case opened: caseId={}, session={}, route={}, preset={}, entry={}",
                caseEntity.getId(), session.getId(), route.outlineRoute(), route.noSuccessPreset(), entrySource);
        return result;
    }

    /**
     * 候选题创建（题目确认制第一步）：插入未确认的候选题。
     * 治理面由模型在磋商中设计题目后落库；表单入口由前端提交草稿。
     * 重复调用追加候选题（同 focus 不去重，由发起人勾选时取舍）。
     */
    @Transactional(rollbackFor = Exception.class)
    public List<Long> createCandidateQuestions(Long caseId, String outlineRoute,
                                               List<QuestionDraft> drafts) {
        InterviewSessionEntity session = requireGovernanceCase(caseId, InterviewSessionStateMachine.DRAFT);
        if (drafts == null || drafts.isEmpty()) {
            throw new IllegalArgumentException("drafts must not be empty");
        }
        List<InterviewQuestionEntity> existing = questionMapper.selectList(
                new LambdaQueryWrapper<InterviewQuestionEntity>()
                        .eq(InterviewQuestionEntity::getCaseId, caseId));
        int nextSeq = existing.stream()
                .map(InterviewQuestionEntity::getSeqNo)
                .filter(java.util.Objects::nonNull)
                .max(Integer::compareTo)
                .orElse(0) + 1;

        List<Long> ids = new java.util.ArrayList<>(drafts.size());
        List<String> privateValues = knownPrivateTranscriptValues(caseId);
        for (QuestionDraft draft : drafts) {
            InterviewQuestionEntity q = new InterviewQuestionEntity();
            q.setCaseId(caseId);
            q.setOutlineRoute(outlineRoute == null ? "T1" : outlineRoute);
            q.setSeqNo(nextSeq++);
            q.setContent(Sanitizer.sanitize(draft.content(), privateValues).sanitizedText());
            q.setFocusLabel(Sanitizer.sanitize(draft.focusLabel(), privateValues).sanitizedText());
            q.setRiskHint(Sanitizer.sanitize(draft.riskHint(), privateValues).sanitizedText());
            q.setConfirmed(0);
            q.setAnswerStatus("PENDING");
            q.setProbeRounds(0);
            q.setDepthLimit(AngleLadder.depthLimit(draft.core()));
            q.setIsCore(draft.core() ? 1 : 0);
            questionMapper.insert(q);
            ids.add(q.getId());
        }
        log.info("Created {} candidate questions for case {}", ids.size(), caseId);
        return ids;
    }

    /** 候选题草稿。 */
    public record QuestionDraft(String content, String focusLabel, String riskHint, boolean core) {
        public static QuestionDraft of(String content, String focusLabel) {
            return new QuestionDraft(content, focusLabel, null, false);
        }
    }

    /**
     * 题目确认制：确认候选题（只有确认题进入访谈，未选题不计未回答）。
     */
    @Transactional(rollbackFor = Exception.class)
    public int confirmQuestions(Long caseId, List<Long> questionIds) {
        InterviewSessionEntity session = requireGovernanceCase(caseId,
                InterviewSessionStateMachine.DRAFT, InterviewSessionStateMachine.QUESTIONS_CONFIRMED);
        if (questionIds == null || questionIds.isEmpty()) {
            throw new IllegalArgumentException("questionIds must not be empty");
        }
        List<InterviewQuestionEntity> questions = questionMapper.selectList(
                new LambdaQueryWrapper<InterviewQuestionEntity>()
                        .eq(InterviewQuestionEntity::getCaseId, caseId));
        java.util.Set<Long> selectedIds = new java.util.LinkedHashSet<>(questionIds);
        if (selectedIds.size() != questionIds.size()
                || !questions.stream().map(InterviewQuestionEntity::getId).collect(java.util.stream.Collectors.toSet())
                .containsAll(selectedIds)) {
            throw new IllegalArgumentException("questionIds must all belong to case " + caseId);
        }
        int confirmed = 0;
        for (InterviewQuestionEntity q : questions) {
            boolean shouldConfirm = selectedIds.contains(q.getId());
            InterviewQuestionEntity update = new InterviewQuestionEntity();
            update.setId(q.getId());
            update.setConfirmed(shouldConfirm ? 1 : 0);
            questionMapper.updateById(update);
            if (shouldConfirm) {
                confirmed++;
            }
        }
        if (confirmed == 0) {
            throw new IllegalArgumentException("none of the questionIds belong to case " + caseId);
        }
        if (InterviewSessionStateMachine.DRAFT.equals(session.getStatus())) {
            // 治理面推进 DRAFT → QUESTIONS_CONFIRMED
            stateMachine.transition(session.getId(), InterviewSessionStateMachine.QUESTIONS_CONFIRMED,
                    InterviewSessionStateMachine.Actor.GOVERNANCE);
        }
        return confirmed;
    }

    private InterviewSessionEntity requireGovernanceCase(Long caseId, String... allowedStates) {
        authorizationService.requireOperation(InterviewAuthorizationService.INITIATE);
        if (caseId == null || caseId <= 0 || caseMapper.selectById(caseId) == null) {
            throw new IllegalArgumentException("case not found: " + caseId);
        }
        InterviewSessionEntity session = sessionMapper.selectOne(new LambdaQueryWrapper<InterviewSessionEntity>()
                .eq(InterviewSessionEntity::getCaseId, caseId)
                .orderByDesc(InterviewSessionEntity::getId)
                .last("LIMIT 1 FOR UPDATE"));
        if (session == null) throw new IllegalArgumentException("session not found for case: " + caseId);
        authorizationService.requireInitiator(session.getId(), InterviewAuthorizationService.INITIATE);
        if (session.getStatus() == null
                || java.util.Arrays.stream(allowedStates).noneMatch(session.getStatus()::equals)) {
            throw new IllegalArgumentException("question sheet is locked in state " + session.getStatus());
        }
        return session;
    }

    /** 本人确认前的原候选题，不授予新的受访/管理权限；正式卖方另走原绑定入口。 */
    public List<Map<String,Object>> ordinaryCandidateQuestions(Long caseId){
        authorizationService.requireInitiatorForCase(caseId,InterviewAuthorizationService.INITIATE);
        var c=caseMapper.selectById(caseId);
        if(c==null||!List.of("STORE_MANAGER","AGENT_DEAL","NEW_HOUSE_FIELD","COMMUNITY_EXPERT").contains(c.getScene()))
            throw new IllegalArgumentException("ordinary interview required");
        return questionMapper.selectList(new LambdaQueryWrapper<InterviewQuestionEntity>()
                .eq(InterviewQuestionEntity::getCaseId,caseId).orderByAsc(InterviewQuestionEntity::getSeqNo,InterviewQuestionEntity::getId))
            .stream().map(q->Map.<String,Object>of("questionId",Long.toString(q.getId()),
                "content",java.util.Objects.toString(Sanitizer.redactCredentials(q.getContent()),""),
                "focusLabel",java.util.Objects.toString(Sanitizer.redactCredentials(q.getFocusLabel()),""),
                "confirmed",Integer.valueOf(1).equals(q.getConfirmed()),"core",Integer.valueOf(1).equals(q.getIsCore()))).toList();
    }

    /** 当前题（按预算序号的第一个未答确认题）。 */
    public InterviewQuestionEntity currentQuestion(Long caseId) {
        return questionMapper.selectList(new LambdaQueryWrapper<InterviewQuestionEntity>()
                        .eq(InterviewQuestionEntity::getCaseId, caseId)
                        .eq(InterviewQuestionEntity::getConfirmed, 1)
                        .eq(InterviewQuestionEntity::getAnswerStatus, "PENDING")
                        .orderByAsc(InterviewQuestionEntity::getSeqNo)
                        .last("LIMIT 1"))
                .stream().findFirst().orElse(null);
    }

    /** 已确认题数。 */
    public long confirmedCount(Long caseId) {
        return questionMapper.selectCount(new LambdaQueryWrapper<InterviewQuestionEntity>()
                .eq(InterviewQuestionEntity::getCaseId, caseId)
                .eq(InterviewQuestionEntity::getConfirmed, 1));
    }

    /** 已答题数。 */
    public long answeredCount(Long caseId) {
        return questionMapper.selectCount(new LambdaQueryWrapper<InterviewQuestionEntity>()
                .eq(InterviewQuestionEntity::getCaseId, caseId)
                .eq(InterviewQuestionEntity::getConfirmed, 1)
                .eq(InterviewQuestionEntity::getAnswerStatus, "ANSWERED"));
    }
}
