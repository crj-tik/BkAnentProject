package com.bkanent.interview.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bkanent.interview.entity.InterviewSessionEntity;
import com.bkanent.interview.mapper.InterviewSessionMapper;
import com.bkanent.interview.service.OwnerTradeInvitationService;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * 会话状态机：状态推进唯一入口 + 推进权限表 + 乐观锁。
 *
 * <p>治理面（开台/导演指令）、运行面（话轮推进）、补偿器（归集）三方
 * 写同一会话——状态列只能经本类变更，任何入口不得直接 UPDATE 状态。</p>
 */
@Component
public class InterviewSessionStateMachine {

    private static final Logger log = LoggerFactory.getLogger(InterviewSessionStateMachine.class);

    /** 会话状态。 */
    public static final String DRAFT = "DRAFT";
    public static final String QUESTIONS_CONFIRMED = "QUESTIONS_CONFIRMED";
    public static final String IN_PROGRESS = "IN_PROGRESS";
    public static final String CLOSING_LOCKED = "CLOSING_LOCKED";
    public static final String COLLECT_PENDING = "COLLECT_PENDING";
    public static final String ARCHIVED = "ARCHIVED";

    /**
     * 推进权限表：目标状态 → 允许的推进方（对齐 design D3：
     * →QUESTIONS_CONFIRMED/→IN_PROGRESS 仅治理面；→CLOSING_LOCKED 仅运行面
     * （含导演指令触发的运行面收束）；→COLLECT_PENDING/→ARCHIVED 仅补偿器）。
     */
    public enum Actor { GOVERNANCE, RUNTIME, COMPENSATOR }

    private static final java.util.Map<String, Set<String>> TRANSITIONS = java.util.Map.of(
            QUESTIONS_CONFIRMED, Set.of("GOVERNANCE"),
            IN_PROGRESS, Set.of("GOVERNANCE"),
            CLOSING_LOCKED, Set.of("RUNTIME"),
            COLLECT_PENDING, Set.of("COMPENSATOR"),
            ARCHIVED, Set.of("COMPENSATOR")
    );

    /** 状态推进非法异常。 */
    public static class IllegalTransitionException extends RuntimeException {
        public IllegalTransitionException(String message) {
            super(message);
        }
    }

    private final InterviewSessionMapper sessionMapper;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.interview.service.InterviewTradeBoundary tradeBoundary;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private OwnerTradeInvitationService ownerInvitations;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private JdbcTemplate jdbc;

    public boolean isHistoricalOnly(InterviewSessionEntity session){
        return tradeBoundary!=null&&tradeBoundary.legacyUnbound(session);
    }

    public InterviewSessionStateMachine(InterviewSessionMapper sessionMapper) {
        this.sessionMapper = sessionMapper;
    }

    /**
     * 推进会话状态（带乐观锁与权限校验）。
     *
     * @param sessionId 会话 ID
     * @param target    目标状态（常量）
     * @param actor     推进方
     * @return 推进后的实体
     */
    public InterviewSessionEntity transition(Long sessionId, String target, Actor actor) {
        return advance(sessionId,target,actor,false,false);
    }

    /** 仅原发起人已核INITIATE/MANAGE的真实开始入口，串行核当前外部关系与既有状态前置。 */
    @Transactional(rollbackFor=Exception.class)
    public InterviewSessionEntity startOwnerTrade(Long sessionId,Runnable currentInitiator) {
        if(ownerInvitations==null||jdbc==null)throw new IllegalTransitionException("正式业主外部参与尚未开放");
        if(jdbc.queryForList("SELECT id FROM interview_session WHERE id=? AND deleted=0 FOR UPDATE",Long.class,sessionId).size()!=1)
            throw new IllegalTransitionException("无法核实本场");
        currentInitiator.run();
        ownerInvitations.requireStartEligible(sessionId);
        var result=advance(sessionId,IN_PROGRESS,Actor.GOVERNANCE,true,false);
        currentInitiator.run();
        return result;
    }

    /** 运行面仅精确外部短凭据可自然收尾；最终回执事务仍锁关系复核。 */
    InterviewSessionEntity closeOwnerTrade(Long sessionId,OwnerTradeInvitationService invitations,OwnerTradeInvitationService.RespondLease lease) {
        if(ownerInvitations==null||ownerInvitations!=invitations||lease==null||lease.sessionId()!=sessionId)
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        invitations.requireCurrent(lease);
        return advance(sessionId,CLOSING_LOCKED,Actor.RUNTIME,false,true);
    }

    /** 补偿器复用原私有归集；正式业主仅接受真实本场外部已闭合回执及实际落库应答。 */
    public boolean canCollect(InterviewSessionEntity session) {
        if(session==null||isHistoricalOnly(session))return false;
        if(!"OWNER_TRADE".equals(session.getEntrySource()))return true;
        if(jdbc==null)return false;
        var proven=jdbc.query("""
            SELECT r.external_participant_id,r.request_key,r.reply,t.sanitized_content
              FROM interview_turn_receipt r JOIN interview_turn t ON t.session_id=r.session_id
               AND t.idempotency_key=r.request_key AND t.role='INTERVIEWER' AND t.deleted=0
             WHERE r.session_id=? AND r.receipt_origin='EXTERNAL_RESPOND'
               AND r.actor_id IS NULL AND r.receipt_status='COMPLETED' AND r.closed=TRUE
            """,(rs,n)->InterviewTurnReceiptService.canonicalUuid(rs.getString(1))
                     &&InterviewTurnReceiptService.canonicalUuid(rs.getString(2))
                     &&rs.getString(3)!=null&&rs.getString(3).equals(rs.getString(4)),session.getId());
        return proven.size()==1&&Boolean.TRUE.equals(proven.get(0));
    }

    private InterviewSessionEntity advance(Long sessionId,String target,Actor actor,boolean ownerStart,boolean ownerClose) {
        InterviewSessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null) {
            throw new IllegalTransitionException("session not found: " + sessionId);
        }
        if(isHistoricalOnly(session))throw new IllegalTransitionException("旧无原交易绑定的二手访谈仅保留历史");
        // 仅新的真实外部能力解锁已确认题→开始→自然收尾→同域私有归集。
        boolean owner="OWNER_TRADE".equals(session.getEntrySource());
        if((ownerStart||ownerClose)&&!owner)throw new IllegalTransitionException("不是正式业主场次");
        if(owner&&!QUESTIONS_CONFIRMED.equals(target)
                &&!(ownerStart&&IN_PROGRESS.equals(target)&&Actor.GOVERNANCE.equals(actor))
                &&!(ownerClose&&CLOSING_LOCKED.equals(target)&&Actor.RUNTIME.equals(actor))
                &&!(Actor.COMPENSATOR.equals(actor)&&(COLLECT_PENDING.equals(target)||ARCHIVED.equals(target))&&canCollect(session)))
            throw new IllegalTransitionException("正式业主场次当前操作不满足外部参与事实");
        String current = session.getStatus();
        if (!isAllowed(target, actor)) {
            throw new IllegalTransitionException(
                    "actor " + actor + " not allowed to transition session to " + target);
        }
        if (current.equals(target)) {
            return session;
        }
        String expectedPrev = expectedPrevious(target);
        if (expectedPrev != null && !expectedPrev.equals(current)) {
            throw new IllegalTransitionException(
                    "session " + sessionId + " in " + current + " cannot jump to " + target);
        }

        InterviewSessionEntity update = new InterviewSessionEntity();
        update.setId(sessionId);
        update.setStatus(target);
        update.setVersion(session.getVersion() + 1);
        if (IN_PROGRESS.equals(target)) {
            update.setStartedAt(LocalDateTime.now());
        }
        if (CLOSING_LOCKED.equals(target)) {
            update.setClosingLocked(1);
            update.setClosedAt(LocalDateTime.now());
        }
        int rows = sessionMapper.update(update,
                new LambdaQueryWrapper<InterviewSessionEntity>()
                        .eq(InterviewSessionEntity::getId, sessionId)
                        .eq(InterviewSessionEntity::getVersion, session.getVersion()));
        if (rows == 0) {
            throw new IllegalTransitionException(
                    "optimistic lock conflict on session " + sessionId + " -> " + target);
        }
        log.info("Session {} transitioned {} -> {} by {}", sessionId, current, target, actor);
        return sessionMapper.selectById(sessionId);
    }

    /** 目标状态的前置状态（null = 无固定前置）。 */
    static String expectedPrevious(String target) {
        return switch (target) {
            case QUESTIONS_CONFIRMED -> DRAFT;
            case IN_PROGRESS -> QUESTIONS_CONFIRMED;
            case CLOSING_LOCKED -> IN_PROGRESS;
            case COLLECT_PENDING -> CLOSING_LOCKED;
            case ARCHIVED -> COLLECT_PENDING;
            default -> null;
        };
    }

    /** 权限判定（包级可见以便单测防回归）。 */
    static boolean isAllowed(String target, Actor actor) {
        return target != null && actor != null && TRANSITIONS.getOrDefault(target, Set.of()).contains(actor.name());
    }

    /** 按创建人列出会话（双入口无差别查询）。 */
    public List<InterviewSessionEntity> listByCreator(String creatorWorkNo) {
        return sessionMapper.selectList(new LambdaQueryWrapper<InterviewSessionEntity>()
                .eq(InterviewSessionEntity::getCreatorWorkNo, creatorWorkNo)
                .orderByDesc(InterviewSessionEntity::getId));
    }
}
