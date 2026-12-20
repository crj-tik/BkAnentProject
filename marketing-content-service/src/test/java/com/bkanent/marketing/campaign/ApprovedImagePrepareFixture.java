package com.bkanent.marketing.campaign;

import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.Map;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 装配真实的审批投影和首发准备；演习即使误走到发送也会失败。 */
public final class ApprovedImagePrepareFixture {
    private ApprovedImagePrepareFixture() { }
    public static DepartmentPublicationHandler forReadiness(JdbcTemplate jdbc,ObjectMapper json,ReviewedImageArtifacts artifacts) {
        var queue=new RocketMqPublicationQueue(new ApprovedPublicationContent(jdbc,json),artifacts,json,Clock.systemUTC(),
                "isolated-approved-image-prepare",(message,timeout)->{throw new AssertionError("不得发出渠道调用");});
        var beans=new StaticListableBeanFactory(Map.of("queue",queue));
        var workflow=new DepartmentPublicationWorkflow(jdbc,json,new DepartmentPublicationAuthority(jdbc,json),
                beans.getBeanProvider(VerifiedPublicationPort.class),new DepartmentPublicationDeliveryLedger(jdbc),
                new DataSourceTransactionManager(jdbc.getDataSource()),Clock.systemUTC());
        return new DepartmentPublicationHandler(workflow,json);
    }
}
