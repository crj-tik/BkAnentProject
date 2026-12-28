package com.bkanent.listing.rag;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.JdbcTemplate;

/** 同一测试数据源和事务；只在实际佣金金额行写入后推进日票验证时钟。 */
final class CommissionDayTicketTiming {
    private final AtomicLong skew=new AtomicLong();
    private final AtomicBoolean advance=new AtomicBoolean();
    final Clock clock=new Clock(){
        @Override public ZoneId getZone(){return ZoneId.of("UTC");}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return Instant.now().plusSeconds(skew.get());}
    };
    JdbcTemplate commissionJdbc(JdbcTemplate base){
        return new JdbcTemplate(base.getDataSource()){
            @Override public int update(String sql,Object... args){
                int changed=super.update(sql,args);
                if(changed==1&&sql.contains("INSERT INTO listing_commission_terms(")&&advance.getAndSet(false))skew.set(6);
                return changed;
            }
        };
    }
    void expireAfterNextWrite(){advance.set(true);}
    void reset(){skew.set(0);advance.set(false);}
    boolean advanced(){return skew.get()>=6;}
}
