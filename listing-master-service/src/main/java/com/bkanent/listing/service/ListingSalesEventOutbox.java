package com.bkanent.listing.service;

import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.sales.SalesBusinessEvent.Event;
import com.bkanent.common.sales.SalesBusinessEvent.Kind;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.*;

/** 真实业务事务内只追加最小经营事件；不直接发送MQ，不查询其他业务。 */
@Service
public final class ListingSalesEventOutbox {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ListingSalesFactsService facts;
    public ListingSalesEventOutbox(JdbcTemplate jdbc,ObjectMapper json,ListingSalesFactsService facts){
        this.jdbc=jdbc;this.json=json;this.facts=facts;
    }
    public void append(Kind kind,String signing,String factRef,long recordedMs){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("经营事件必须在原业务事务内");
        boolean refund=kind==Kind.COMMISSION_REFUNDED;
        var basis=facts.eventBasis(signing,kind==Kind.SIGNING_CORRECTED,kind==Kind.COMMISSION_CONFIRMED?factRef:null,
                kind==Kind.SOURCE_RECOVERED,refund?factRef:null);
        var months=new TreeSet<String>();
        if(basis!=null){
            if(kind!=Kind.COMMISSION_CONFIRMED&&!refund)addMonth(months,basis.signedAt());
            if(kind==Kind.SIGNING_CORRECTED)addMonth(months,basis.previousSignedAt());
            if(Set.of(Kind.TRANSFER_COMPLETED,Kind.TRANSFER_VOIDED,Kind.COMMISSION_CONFIRMED,Kind.COMMISSION_REFUNDED,Kind.SOURCE_RECOVERED).contains(kind))addMonth(months,basis.completedAt());
        }
        // 新退款确认必须具有原月份及原侧真实来源，否则整笔回滚；不接受确认成功却漏发回算待办。
        if(refund&&(basis==null||months.size()!=1))throw new IllegalStateException("退款确认缺少原完成月来源");
        String eventId=SalesBusinessEvent.deterministicId(kind,factRef);
        // 旧资料缺公司或实际发生月时，保存明确阻塞记录，不用当前经办的公司或登记时间代替。
        if(basis==null||months.isEmpty()){
            jdbc.update("""
                INSERT INTO listing_sales_event_outbox(event_id,event_kind,fact_ref,payload,state,next_attempt_ms,created_ms,error_code)
                VALUES(?,?,?,NULL,'BLOCKED_SOURCE',?,?,?)
                """,eventId,kind.name(),factRef,recordedMs,recordedMs,basis==null?"COMPANY_SOURCE_UNKNOWN":"MONTH_SOURCE_UNKNOWN");
            return;
        }
        Event event=SalesBusinessEvent.unsigned(kind,basis.company(),factRef,List.copyOf(months),basis.routingKeys(),recordedMs);
        try{
            jdbc.update("""
                INSERT INTO listing_sales_event_outbox(event_id,event_kind,fact_ref,payload,state,next_attempt_ms,created_ms)
                VALUES(?,?,?,?,'PENDING',?,?)
                """,eventId,kind.name(),factRef,json.writeValueAsString(event),recordedMs,recordedMs);
        }catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("经营事件序列化失败",e);}
    }
    private static void addMonth(Set<String> months,Long ms){
        if(ms!=null&&ms>0)months.add(YearMonth.from(Instant.ofEpochMilli(ms).atZone(ZoneId.of("Asia/Shanghai"))).toString());
    }
}
