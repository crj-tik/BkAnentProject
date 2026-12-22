package com.bkanent.agent.workflow;

import com.bkanent.common.authz.HandoffIsolatedAdminSupport;
import com.bkanent.common.authz.HrHandoffIngress;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,"handoff.hr-rehearsal.agent-original-business-enabled"},havingValue="true")
class AgentHrDraftOriginConfiguration {
    @Bean AgentHrDraftBusinessOrigin agentHrDraftBusinessOrigin(JdbcTemplate jdbc,ObjectMapper json,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new AgentHrDraftBusinessOrigin(jdbc,json,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
    }
}
