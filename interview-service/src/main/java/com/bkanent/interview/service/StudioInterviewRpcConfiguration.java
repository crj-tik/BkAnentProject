package com.bkanent.interview.service;

import com.bkanent.common.rpc.StudioInterviewRpcService;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import com.bkanent.interview.mapper.*;
import com.bkanent.interview.tool.InterviewTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** 显式条件配置，开关关闭时不注册 RPC、不读取本入口的服务身份材料。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="interview.studio-v3.enabled",havingValue="true")
public class StudioInterviewRpcConfiguration {
    @Bean ServiceBean<StudioInterviewRpcService> studioInterviewRpc(ApplicationContext ctx,JdbcTemplate db,PlatformTransactionManager manager,
            InterviewTools tools,InterviewAuthorizationService permissions,InterviewSessionMapper sessions,InterviewCaseMapper cases,
            InterviewQuestionMapper questions,ObjectMapper json,InterviewAuthorizationProperties auth,
            @Value("${interview.studio-v3.agent-key-id:agent-service-current}") String agentKeyId,
            @Value("${interview.studio-v3.agent-public-key:}") String agentPublicKey,
            @Value("${service.identity.key-id:interview-service-current}") String keyId,
            @Value("${service.identity.private-key-file:}") String privateKeyPath){
        var provider=new StudioInterviewRpcProvider(db,manager,tools,permissions,sessions,cases,questions,json,auth,agentKeyId,agentPublicKey,keyId,privateKeyPath);
        var bean=new ServiceBean<StudioInterviewRpcService>(ctx);bean.setInterface(StudioInterviewRpcService.class);
        bean.setGroup("studio-ordinary-interview");bean.setVersion("1.0");bean.setSerialization("fastjson2ctor");bean.setPreferSerialization("fastjson2ctor");
        bean.setRef(provider);return bean;
    }
}
