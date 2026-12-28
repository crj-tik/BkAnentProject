package com.bkanent.listing.service;

import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="listing.sales-events",name="enabled",havingValue="true")
class ListingSalesEventMqConfiguration {
    @Bean(name="listingSalesBusinessProducer",initMethod="start",destroyMethod="shutdown")
    DefaultMQProducer producer(@Value("${listing.sales-events.namesrv:}")String namesrv,
                              @Value("${listing.sales-events.producer-group:listing-sales-events-v1}")String group){
        if(namesrv.isBlank()||!group.matches("[A-Za-z0-9_-]{1,100}"))throw new IllegalArgumentException("经营事件MQ配置未完成");
        var producer=new DefaultMQProducer(group);producer.setNamesrvAddr(namesrv);
        producer.setRetryTimesWhenSendFailed(0);producer.setRetryTimesWhenSendAsyncFailed(0);producer.setRetryAnotherBrokerWhenNotStoreOK(false);
        return producer;
    }
    @Bean
    ListingSalesEventDispatcher.Transport listingSalesEventTransport(@Qualifier("listingSalesBusinessProducer")DefaultMQProducer producer){
        return (id,payload)->{
            var result=producer.send(new Message(ListingSalesEventDispatcher.TOPIC,"LISTING",id,payload),3000);
            return result!=null&&result.getSendStatus()==SendStatus.SEND_OK&&result.getMessageQueue()!=null
                &&ListingSalesEventDispatcher.TOPIC.equals(result.getMessageQueue().getTopic())&&result.getMsgId()!=null&&!result.getMsgId().isBlank();
        };
    }
}
