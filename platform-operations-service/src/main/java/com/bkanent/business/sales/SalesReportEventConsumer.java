package com.bkanent.business.sales;

import com.bkanent.common.sales.SalesBusinessEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.core.JsonParser;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.common.message.MessageExt;

import java.security.PublicKey;
import java.time.Clock;
import java.util.List;
import java.util.Map;

/** 专用经营事件入口，不是用户查询入口；只有独立来源验签及数据库事务提交后才ACK。 */
public final class SalesReportEventConsumer implements MessageListenerConcurrently {
    private final SalesReportRepository repository;
    private final ObjectMapper json;
    private final Map<String,PublicKey> keys;
    private final Clock clock;
    private final Runnable kick;
    public SalesReportEventConsumer(SalesReportRepository repository,ObjectMapper json,Map<String,PublicKey> keys,Clock clock,Runnable kick){
        if(keys==null||keys.isEmpty())throw new IllegalArgumentException("经营事件缺少来源公钥");
        this.repository=repository;this.json=json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.keys=Map.copyOf(keys);this.clock=clock;this.kick=java.util.Objects.requireNonNull(kick);
    }
    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages,ConsumeConcurrentlyContext context){
        if(messages==null||messages.isEmpty())return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        for(var message:messages){
            try{
                if(message==null||!SalesBusinessEvent.TOPIC.equals(message.getTopic())||message.getBody()==null
                        ||message.getBody().length==0||message.getBody().length>16384)
                    throw new IllegalArgumentException("经营事件格式不正确");
                var event=json.readValue(message.getBody(),SalesBusinessEvent.Event.class);
                SalesBusinessEvent.verify(event,keys);
                repository.acceptVerifiedEvent(event,clock.millis());
                // 已真实持久化才主动唤醒；若执行器繁忙，已有定时的待办恢复仍会处理。
                try{kick.run();}catch(RuntimeException busy){/* 耐久收件已完成，不以调度失败冒充写库失败。 */}
            }catch(Exception failure){
                // 无签名/冲突/写库失败不ACK；已提交的前一条在MQ重投时仍按原eventId去重。
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        }
        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }
}
