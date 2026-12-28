package com.bkanent.interview.service;

import com.bkanent.interview.engine.Sanitizer;
import com.bkanent.interview.entity.*;
import com.bkanent.interview.mapper.*;
import com.bkanent.interview.runtime.InterviewSessionStateMachine;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class InterviewLegacyTradeAssetFenceTest {
    @org.junit.jupiter.api.BeforeAll static void initialize(){
        var assistant=new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),"legacy-secondary-history");
        for(var entity:java.util.List.of(InterviewReportTaskEntity.class,InterviewAssetEntity.class)){
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant,entity);
            com.baomidou.mybatisplus.core.toolkit.LambdaUtils.installCache(com.baomidou.mybatisplus.core.metadata.TableInfoHelper.getTableInfo(entity));
        }
    }
    @Test void archivedSecondaryAssetRemainsPrivateHistoricalSourceButCannotGenerateOrPubliclyReuse() {
        var assets=mock(InterviewAssetMapper.class);
        var cases=mock(InterviewCaseMapper.class);
        var sessions=mock(InterviewSessionMapper.class);
        var auth=mock(InterviewAuthorizationService.class);
        var c=new InterviewCaseEntity();c.setId(5L);c.setScene("SECOND_HAND_PARTY");
        var s=new InterviewSessionEntity();s.setId(7L);s.setCaseId(5L);s.setStatus(InterviewSessionStateMachine.ARCHIVED);s.setEntrySource("FORM");
        var a=new InterviewAssetEntity();a.setId(9L);a.setCaseId(5L);a.setSessionId(7L);a.setVisibility("PUBLISHED");
        a.setArchiveGrade("L3");a.setPublicationRevision(1);a.setContent("合成原历史记录");a.setContentRevision(1);
        a.setSanitizationRevision(Sanitizer.VERSION);a.setContentHash(InterviewAssetService.sha256(a.getContent()));
        when(assets.selectById(9L)).thenReturn(a);when(cases.selectById(5L)).thenReturn(c);when(sessions.selectById(7L)).thenReturn(s);
        var service=new InterviewAssetService(assets,cases,sessions,auth);
        assertTrue(service.isUsableReportSource(a),"保留已形成的授权历史");
        assertFalse(service.isPubliclyEligible(a),"旧无绑定不再作为当前公开正式来源使用");
        assertThrows(IllegalArgumentException.class,()->service.requireReportSource(5L,9L));
        var tasks=mock(InterviewReportTaskMapper.class);var reports=mock(InterviewReportMapper.class);
        var task=new InterviewReportTaskEntity();task.setId(12L);task.setCaseId(5L);task.setSessionId(7L);task.setAssetId(9L);
        task.setSourceContentHash(a.getContentHash());task.setSourceRevision(1);task.setSourceSanitizationRevision(Sanitizer.VERSION);
        task.setTemplateVersion(InterviewReportService.TEMPLATE_VERSION);
        when(tasks.selectOne(any())).thenReturn(task);when(assets.selectOne(any())).thenReturn(a);
        when(tasks.update(isNull(),any())).thenReturn(1);
        // 已排队的旧报告任务也不能在部署后提交新结果。
        var committer=new InterviewReportTaskCommitter(tasks,reports,assets,service);
        assertFalse(committer.complete(new InterviewReportTaskCommitter.Claim(12L,"synthetic",1),new InterviewReportEntity()));
        verifyNoInteractions(reports);
        // 已有公开历史仍能安全撤回，不通过本路径授予新发布。
        when(assets.update(isNull(),any())).thenReturn(1);
        assertTrue(service.revokePublication(9L));
        verify(auth).requireExistingPublicationRevocationForCase(5L);
        verify(auth,never()).requireInitiatorForCase(5L,InterviewAssetService.PUBLISH);
    }
}
