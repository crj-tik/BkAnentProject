package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aAuthorizationProperties;
import com.bkanent.common.a2a.OfficialA2aAgentExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.a2a.server.agentexecution.AgentExecutor;
import io.a2a.spec.AgentCapabilities;
import io.a2a.spec.AgentCard;
import io.a2a.spec.AgentSkill;
import java.net.URI;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 仅显式启用且当前受签授权已启用时安装确定性 SDK 入口；不开放普通模型型对话或旧凭据。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="spring.ai.alibaba.a2a.server.enabled",havingValue="true")
public class CustomerMatchingA2aConfiguration {
    @Bean AgentExecutor customerMatchingA2aExecutor(ObjectMapper json,CustomerMatchingWorkflowHandler action,
                                                     A2aAuthorizationProperties authorization){
        requireVersioned(authorization);
        return new OfficialA2aAgentExecutor(CustomerMatchingWorkflowHandler.AGENT,json,action);
    }
    @Bean
    com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler customerMatchingHttpHandler(
            AgentCard card,AgentExecutor executor,com.bkanent.common.a2a.A2aContextExecutorProvider contexts) {
        // starter 的自动 Handler 只识别图 Agent；纯结构入口复用它的真实 SDK 工厂，
        // 仍由 common-a2a 已有 BeanPostProcessor 包装原签名守卫，而不伪造图/模型。
        var factory=new com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerHandlerAutoConfiguration();
        var push=factory.pushConfigStore();
        var handler=factory.requestHandler(executor,factory.taskStore(),factory.queueManager(),
                push,factory.pushSender(push),contexts);
        return factory.jsonRpcA2aRequestHandler(factory.jsonrpcHandler(card,handler));
    }
    @Bean AgentCard customerMatchingAgentCard(@Value("${customer.matching.a2a-url:}") String endpoint,
                                              A2aAuthorizationProperties authorization){
        requireVersioned(authorization);
        URI uri;
        try { uri=URI.create(endpoint).parseServerAuthority(); }
        catch(Exception failure){throw new IllegalStateException("Invalid customer matching endpoint");}
        if(!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null
                ||!"/a2a".equals(uri.getRawPath())||uri.getRawQuery()!=null||uri.getRawFragment()!=null)
            throw new IllegalStateException("Customer matching requires configured HTTPS /a2a endpoint");
        return new AgentCard.Builder().name(CustomerMatchingWorkflowHandler.AGENT)
                .description("Customer matching structured business action").url(uri.toASCIIString())
                .version("1.0.0").protocolVersion("0.2.5")
                .capabilities(new AgentCapabilities(false,false,true,List.of()))
                .defaultInputModes(List.of("application/json")).defaultOutputModes(List.of("application/json"))
                .skills(List.of(new AgentSkill(CustomerMatchingWorkflowHandler.ACTION,"客户匹配结构动作",
                        "匹配事实未就绪时返回明确等待或失败",List.of("customer"),List.of(),List.of("application/json"),List.of("application/json")),
                        new AgentSkill(com.bkanent.common.a2a.workflow.WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION,
                            "确认正式购房需求","只提交明确结束的原工作需求",List.of("customer"),List.of(),List.of("application/json"),List.of("application/json"))))
                .build();
    }
    private static void requireVersioned(A2aAuthorizationProperties authorization){
        if(!authorization.isEnabled())throw new IllegalStateException("Customer matching requires versioned A2A authorization");
    }
}
