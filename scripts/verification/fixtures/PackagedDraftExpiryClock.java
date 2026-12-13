package com.bkanent.agent.workflow;

import com.bkanent.agent.AgentServiceApplication;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

public final class PackagedDraftExpiryClock implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    public static void main(String[] args) {
        // 显式测试入口避免不同 Boot 制品是否注册隐式 initializer 的差异。
        var app = new SpringApplication(AgentServiceApplication.class);
        app.addInitializers(new PackagedDraftExpiryClock());
        app.run(args);
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var file = Path.of(System.getProperty("bk.rehearsal.draft.clock.file"));
        if (!file.isAbsolute() || !file.getFileName().toString().equals("draft-approval-clock")) {
            throw new IllegalStateException("隔离审批时钟必须使用本轮临时文件");
        }
        var clock = new ApprovalClock(file, ZoneOffset.UTC).instance();
        context.addBeanFactoryPostProcessor(factory -> {
            // 仅制品演习载入此类，复用已有时钟构造点；认证、签名验时、Web 和数据库均原样。
            var definition = (AbstractBeanDefinition) factory.getBeanDefinition("supervisedDraftCoordinator");
            definition.setInstanceSupplier(() -> new SupervisedDraftCoordinator(
                    factory.getBean(SupervisedDraftStore.class), factory.getBean(OrchestrationStore.class),
                    factory.getBean(ObjectMapper.class), factory.getBean(SupervisedWorkflowTransport.class),
                    factory.getBean(SessionStreamService.class), clock));
            System.out.println("PACKAGED_DRAFT_EXPIRY_COORDINATOR_CLOCK_ACTIVE");
        });
    }

    private record ApprovalClock(Path file, ZoneId zone) {
        Clock instance() {
            return new Clock() {
                @Override public ZoneId getZone() { return zone; }
                @Override public Clock withZone(ZoneId newZone) { return new ApprovalClock(file, newZone).instance(); }
                @Override public Instant instant() {
                    try {
                        var value = Files.readString(file).strip();
                        return "SYSTEM".equals(value) ? Instant.now() : Instant.parse(value);
                    } catch (IOException missing) {
                        throw new IllegalStateException("无法读取本轮审批时钟", missing);
                    }
                }
            };
        }
    }
}
