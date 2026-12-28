package com.bkanent.business.sales;

import com.bkanent.common.sales.SalesBusinessEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 合成源使用真实Ed25519消息验签、RocketMQ接收入口及H2本地耐久事务。 */
final class SalesReportEventTestFixtures {
    static final String KEY="test-listing-events";
    static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    static final KeyPair SIGNER=key();
    private static KeyPair key(){
        try{return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    static void createTables(JdbcTemplate jdbc)throws Exception{
        for(var name:List.of("20261228_platform_sales_report_versions.sql","20261228_platform_sales_business_events.sql")){
            String ddl=Files.readString(Path.of("..","sql","migrations",name)).split("-- mysql-index",2)[0]
                .replaceAll("(?i) CHARACTER SET ascii COLLATE ascii_bin","")
                .replaceAll("(?i) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
            for(String sql:ddl.split(";"))if(!sql.isBlank())jdbc.execute(sql);
        }
        jdbc.execute("CREATE INDEX idx_sales_event_registered_period ON business_sales_report_head(company_id,business_month,scope_key)");
    }
    static SalesBusinessEvent.Event event(SalesBusinessEvent.Kind kind,long company,List<String> months,List<String> routing){
        return sign(SalesBusinessEvent.unsigned(kind,company,UUID.randomUUID().toString(),months,routing,Instant.now().toEpochMilli()));
    }
    static SalesBusinessEvent.Event sign(SalesBusinessEvent.Event event){
        return SalesBusinessEvent.sign(event,KEY,SIGNER.getPrivate());
    }
    static MessageExt message(SalesBusinessEvent.Event event)throws Exception{
        var msg=new MessageExt();msg.setTopic(SalesBusinessEvent.TOPIC);msg.setBody(JSON.writeValueAsBytes(event));return msg;
    }
    static SalesReportEventConsumer consumer(SalesReportRepository repo,Runnable kick,long at){
        return new SalesReportEventConsumer(repo,JSON,Map.of(KEY,SIGNER.getPublic()),Clock.fixed(Instant.ofEpochMilli(at),ZoneOffset.UTC),kick);
    }
    static ConsumeConcurrentlyStatus receive(SalesReportRepository repo,SalesBusinessEvent.Event event,Runnable kick)throws Exception{
        return consumer(repo,kick,Instant.now().toEpochMilli()).consumeMessage(List.of(message(event)),null);
    }
}
