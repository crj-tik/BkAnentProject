package com.bkanent.business.sales;

import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import java.util.concurrent.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.Map;

/** 默认关闭实际MQ连接；开启必须配置真实Listing独立签名公钥及专用消费组。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="platform-operations.sales",name={"enabled","events-enabled"},havingValue="true")
public class SalesReportEventConsumerConfiguration {
    @Bean(destroyMethod="shutdown")
    ExecutorService salesBusinessEventKick(){
        // 单工作线程、最多一个唤醒信号；消息持久化后不等待网络回读，避免延迟MQ确认。
        return new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(1),
            new ThreadPoolExecutor.DiscardPolicy());
    }

    @Bean(initMethod="start",destroyMethod="shutdown")
    DefaultMQPushConsumer salesBusinessEventListener(SalesReportRepository repository,ObjectMapper json,
            SalesReportRefreshWorker worker,@Qualifier("salesBusinessEventKick")ExecutorService executor,
            @Value("${platform-operations.sales.events-name-server:}")String nameserver,
            @Value("${platform-operations.sales.events-consumer-group:platform-sales-business-events-v1}")String group,
            @Value("${platform-operations.sales.listing-key-id:listing-master-service-current}")String listingKey,
            @Value("${platform-operations.sales.listing-public-key:}")String publicKey) throws Exception {
        if(nameserver.isBlank()||group.isBlank()||listingKey.isBlank()||publicKey.isBlank())
            throw new IllegalStateException("销售经营事件缺少真实MQ或来源身份凭据");
        var consumer=new DefaultMQPushConsumer(group);
        consumer.setNamesrvAddr(nameserver);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setConsumeThreadMin(1);consumer.setConsumeThreadMax(4);
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.subscribe(SalesBusinessEvent.TOPIC,"*");
        consumer.registerMessageListener(new SalesReportEventConsumer(repository,json,
            Map.of(listingKey,ServiceIdentityCrypto.decodePublicKey(publicKey)),Clock.systemUTC(),()->executor.execute(worker::refreshDue)));
        return consumer;
    }
}
