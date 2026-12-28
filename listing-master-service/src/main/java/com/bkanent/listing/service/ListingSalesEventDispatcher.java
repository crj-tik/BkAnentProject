package com.bkanent.listing.service;

import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;

/** 有界只扫传输待办，不轮询经营事实；租约过期可恢复，Broker ACK 后才确认发送。 */
@Service
public final class ListingSalesEventDispatcher {
    public static final String TOPIC="bk-sales-business-events-v1";
    public interface Transport { boolean send(String eventId,byte[] signedBody) throws Exception; }
    private final JdbcTemplate jdbc;private final ObjectMapper json;private final ObjectProvider<Transport> transport;
    private final String keyId,keyFile;private volatile PrivateKey key;
    public ListingSalesEventDispatcher(JdbcTemplate jdbc,ObjectMapper json,ObjectProvider<Transport> transport,
        @Value("${service.identity.key-id:}") String keyId,@Value("${service.identity.private-key-file:}")String keyFile){
        this.jdbc=jdbc;this.json=json;this.transport=transport;this.keyId=keyId;this.keyFile=keyFile;
    }
    @Scheduled(fixedDelayString="${listing.sales-events.dispatch-delay-ms:1000}")
    public void dispatch(){
        var broker=transport.getIfAvailable();if(broker==null)return;
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("MQ不得在业务事务内发送");
        long now=System.currentTimeMillis();
        var ids=jdbc.queryForList("""
            SELECT event_id FROM listing_sales_event_outbox WHERE state IN ('PENDING','RETRY_PENDING')
            AND next_attempt_ms<=? AND (lease_until_ms IS NULL OR lease_until_ms<?)
            ORDER BY next_attempt_ms,created_ms,event_id LIMIT 20
            """,String.class,now,now);
        for(String id:ids)deliver(id,broker);
    }
    private record Pending(String payload,int attempts){}
    private void deliver(String id,Transport broker){
        String lease=UUID.randomUUID().toString();long now=System.currentTimeMillis();
        if(jdbc.update("""
            UPDATE listing_sales_event_outbox SET lease_token=?,lease_until_ms=?
            WHERE event_id=? AND state IN ('PENDING','RETRY_PENDING') AND next_attempt_ms<=?
            AND (lease_until_ms IS NULL OR lease_until_ms<?)
            """,lease,now+15000,id,now,now)!=1)return;
        try{
            var row=jdbc.queryForObject("SELECT payload,attempts FROM listing_sales_event_outbox WHERE event_id=? AND lease_token=?",
               (rs,n)->new Pending(rs.getString(1),rs.getInt(2)),id,lease);
            var unsigned=json.readValue(row.payload(),SalesBusinessEvent.Event.class);
            if(!id.equals(unsigned.eventId()))throw new IllegalStateException("经营事件标识不符");
            var event=SalesBusinessEvent.sign(unsigned,keyId,privateKey());
            if(!broker.send(id,json.writeValueAsBytes(event)))throw new IllegalStateException("MQ未确认");
            jdbc.update("""
                UPDATE listing_sales_event_outbox SET state='SENT',sent_ms=?,lease_token=NULL,lease_until_ms=NULL,error_code=NULL
                WHERE event_id=? AND lease_token=?
                """,System.currentTimeMillis(),id,lease);
        }catch(Exception failure){
            // 发送成功但回执丢失也仍是同一事件ID，消费端按事件幂等；不记消息体/密钥。
            jdbc.update("""
                UPDATE listing_sales_event_outbox SET state='RETRY_PENDING',attempts=CASE WHEN attempts<30 THEN attempts+1 ELSE attempts END,
                next_attempt_ms=?,lease_token=NULL,lease_until_ms=NULL,error_code='DELIVERY_UNCONFIRMED'
                WHERE event_id=? AND lease_token=?
                """,System.currentTimeMillis()+retryDelay(id,lease),id,lease);
        }
    }
    private long retryDelay(String id,String lease){
        var attempts=jdbc.query("SELECT attempts FROM listing_sales_event_outbox WHERE event_id=? AND lease_token=?",
                (r,n)->r.getInt(1),id,lease);
        return Math.min(300000L,1000L<<Math.min(8,attempts.isEmpty()?0:attempts.get(0)));
    }
    private PrivateKey privateKey(){
        var current=key;if(current!=null)return current;
        synchronized(this){if(key==null)key=ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile));return key;}
    }
}
