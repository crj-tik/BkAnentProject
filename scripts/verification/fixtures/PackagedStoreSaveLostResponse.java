package com.bkanent.agent.client;

import com.bkanent.agent.AgentServiceApplication;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

/** 真实调用与签名不变，仅本轮精确业务的成功回包不交给原 Agent。 */
public final class PackagedStoreSaveLostResponse implements ApplicationContextInitializer<ConfigurableApplicationContext>{
    public static void main(String[] args){
        var app=new SpringApplication(AgentServiceApplication.class);
        app.addInitializers(new PackagedStoreSaveLostResponse());
        app.run(args);
    }
    @Override public void initialize(ConfigurableApplicationContext context){
        if(!"1".equals(System.getProperty("bk.rehearsal.linked.save.drop")))throw new IllegalStateException("隔离失回包条件缺失");
        var cfg=context.getEnvironment();
        // 只载入一次性隔离服务进程；保留官方 HTTPS 客户端及正常凭据校验。
        context.addBeanFactoryPostProcessor(factory->{
            var bean=(AbstractBeanDefinition)factory.getBeanDefinition("supervisedWorkflowTransport");
            bean.setInstanceSupplier(()->new SupervisedWorkflowTransport(factory.getBean(ObjectMapper.class),
                    factory.getBean(AgentAuthorizationProperties.class),factory.getBean(A2aBeaconAuthentication.class),
                    cfg.getRequiredProperty("agent.supervised-workflow.listing-uri"),cfg.getRequiredProperty("agent.supervised-workflow.marketing-uri")){
                final java.util.Set<String> fired=ConcurrentHashMap.newKeySet();
                final boolean multiple="1".equals(System.getProperty("bk.rehearsal.linked.save.multi"));
                @Override public JsonNode exchange(String target,String op,String sdk,String session,JsonNode envelope){
                    var result=super.exchange(target,op,sdk,session,envelope);
                    String run=envelope.path("workflowId").textValue();
                    if("marketing-agent".equals(target)&&"marketing.draft.write.own".equals(op)
                            &&"marketing.draft.save".equals(envelope.path("action").textValue())
                            &&"RESUME_DOMAIN".equals(envelope.path("kind").textValue())
                            &&("hr-linked-store-draft".equals(run)||multiple&&"hr-linked-store-draft-second".equals(run))
                            &&"SUCCEEDED".equals(result.path("status").textValue())&&fired.add(run)){
                        System.out.println("HR_LINKED_REAL_MARKETING_SAVE_RESPONSE_DROPPED_ONCE");
                        throw new TransportException();
                    }
                    return result;
                }
            });
        });
    }
}
