package com.bkanent.interview.service;

import com.bkanent.interview.entity.InterviewSessionEntity;
import com.bkanent.interview.mapper.InterviewCaseMapper;
import org.springframework.stereotype.Component;

/** 区分旧无交易绑定二手场次与当前正式开台，保留历史，不把旧场景名当作成交凭证。 */
@Component
public class InterviewTradeBoundary {
    private final InterviewCaseMapper cases;
    public InterviewTradeBoundary(InterviewCaseMapper cases){this.cases=cases;}
    public boolean legacyUnbound(InterviewSessionEntity session) {
        return session!=null&&!"OWNER_TRADE".equals(session.getEntrySource())&&secondary(session.getCaseId());
    }
    public boolean secondary(Long caseId) {
        var c=caseId==null?null:cases.selectById(caseId);
        return c!=null&&"SECOND_HAND_PARTY".equals(c.getScene());
    }
}
