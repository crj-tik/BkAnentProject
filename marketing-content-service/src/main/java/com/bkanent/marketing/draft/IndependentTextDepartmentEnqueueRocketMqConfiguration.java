package com.bkanent.marketing.draft;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.apache.rocketmq.client.impl.factory.MQClientInstance;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageQueue;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(prefix="marketing.independent-text-department-enqueue-v1", name="enabled", havingValue="true")
class IndependentTextDepartmentEnqueueRocketMqConfiguration {
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(IndependentTextDepartmentEnqueueRocketMqConfiguration.class);
    private static final String TAG="INTERNAL_DEPARTMENT_TEXT_REQUESTED";

    @Bean(name="independentTextDepartmentProducer",initMethod="start",destroyMethod="shutdown")
    DefaultMQProducer producer(
            @Value("${marketing.independent-text-department-enqueue-v1.namesrv:}") String namesrv,
            @Value("${marketing.independent-text-department-enqueue-v1.topic:}") String topic,
            @Value("${marketing.independent-text-department-enqueue-v1.broker-address:}") String broker,
            @Value("${marketing.independent-text-department-enqueue-v1.broker-name:}") String brokerName) {
        if (!loopback(namesrv) || !loopback(broker) || !IndependentTextDepartmentEnqueueController.validTopic(topic)
                || !brokerName.matches("[a-zA-Z0-9_-]{1,100}")) throw new IllegalArgumentException("Invalid isolated internal text transport");
        var producer=new DefaultMQProducer("producer-"+topic);
        producer.setNamesrvAddr(namesrv);
        // 专用 producer 不迁移到另一 Broker，不二次发送同一消息，也不借旧渠道配置。
        producer.setRetryTimesWhenSendFailed(0);
        producer.setRetryTimesWhenSendAsyncFailed(0);
        producer.setRetryAnotherBrokerWhenNotStoreOK(false);
        producer.setVipChannelEnabled(false);
        return producer;
    }

    @Bean
    IndependentTextDepartmentEnqueueController.Transport independentTextDepartmentTransport(
            @Qualifier("independentTextDepartmentProducer") DefaultMQProducer producer,ObjectMapper mapper,
            @Value("${marketing.independent-text-department-enqueue-v1.topic:}") String topic,
            @Value("${marketing.independent-text-department-enqueue-v1.broker-address:}") String broker,
            @Value("${marketing.independent-text-department-enqueue-v1.broker-name:}") String brokerName) {
        return new IndependentTextDepartmentEnqueueController.Transport() {
            @Override public String topic() { return topic; }
            @Override public IndependentTextDepartmentEnqueueController.Ack send(String key,
                    IndependentTextDepartmentEnqueueController.Message original,long deadlineMs) throws Exception {
                var instance=producer.getDefaultMQProducerImpl().getMqClientFactory();
                // 查询队列的便捷 API 不刷新实际发送器的 Broker 路由缓存；对同次缓存刷新结果做严格检查。
                instance.updateTopicRouteInfoFromNameServer(topic);
                var route=instance.getAnExistTopicRouteData(topic);
                if (route==null || route.getBrokerDatas().size()!=1) return diagnostic("QUEUE_TOPOLOGY");
                var brokerRoute=route.getBrokerDatas().get(0);
                if (!brokerName.equals(brokerRoute.getBrokerName()) || !brokerRoute.getBrokerAddrs().equals(java.util.Map.of(0L,broker))
                        || !broker.equals(instance.findBrokerAddressInPublish(brokerName))) return diagnostic("BROKER_ROUTE_MISMATCH");
                List<MessageQueue> queues=MQClientInstance.topicRouteData2TopicPublishInfo(topic,route).getMessageQueueList();
                if (queues.size()!=1) return diagnostic("QUEUE_TOPOLOGY");
                var queue=queues.get(0);
                if (!topic.equals(queue.getTopic()) || !brokerName.equals(queue.getBrokerName())) return diagnostic("BROKER_ROUTE_MISMATCH");
                long budget=Math.min(3000,deadlineMs-System.currentTimeMillis());
                if (budget<1) return diagnostic("SEND_DEADLINE");
                // 消息只有冻结的内部引用与作用域，没有业务原文或外部账号。
                var result=producer.send(new Message(topic,TAG,key,mapper.writeValueAsBytes(original)),queue,budget);
                if (result==null || result.getSendStatus()!=SendStatus.SEND_OK) return diagnostic("BROKER_ACK_MISSING");
                if (!queue.equals(result.getMessageQueue())) return diagnostic("BROKER_ACK_WRONG_QUEUE");
                if (System.currentTimeMillis()>=deadlineMs) return diagnostic("BROKER_ACK_LATE");
                return new IndependentTextDepartmentEnqueueController.Ack(topic,brokerName,result.getMsgId(),
                        queue.getQueueId(),result.getQueueOffset());
            }
        };
    }

    private static IndependentTextDepartmentEnqueueController.Ack diagnostic(String reason) {
        // 只保留原因分类，不记录目标标识、原稿、消息键或账户。
        LOG.warn("内部原文消息回执未证：{}",reason);
        return null;
    }

    static boolean loopback(String address) {
        return address!=null && address.matches("127\\.0\\.0\\.1:[1-9][0-9]{0,4}")
                && Integer.parseInt(address.substring(address.lastIndexOf(':')+1))<=65_535;
    }
}
