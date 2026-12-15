package com.bkanent.customer.service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 两次本域数据库提交之间用显式屏障排列迟到回包；不靠睡眠、不伪造外部权限。 */
public class PackagedInquiryVerificationRace {
    private static final long FIRST = 990101;
    private static final LocalDateTime VERIFIED = LocalDateTime.of(2026,12,15,8,0);

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[0].matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/bk_customer\\?.+")
                || !List.of("warm","cold").contains(args[1])) throw new IllegalArgumentException("仅本轮合成回环");
        var data = new DriverManagerDataSource(args[0], "bk_sale_customer_app", Objects.requireNonNull(System.getenv("BK_SALE_CUSTOMER_APP_PW")));
        var jdbc = new JdbcTemplate(data);
        var store = new CustomerInquiryVerificationStore(jdbc,new DataSourceTransactionManager(data));
        if ("warm".equals(args[1])) {
            for (long id=FIRST; id<FIRST+3; id++) {
                jdbc.update("""
                        INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,owner_user_id,broker_id,status,
                            validation_state,checked_listing_version,checked_at)
                        VALUES (?,70003,1,103,401,'OPEN','NEEDS_RECHECK','1',?)
                        """, id,VERIFIED);
            }
            var olderClaimed = new CountDownLatch(1);
            var winnerCommitted = new CountDownLatch(1);
            var workers = Executors.newSingleThreadExecutor();
            try {
                var late = workers.submit(() -> {
                    var earlier = store.claim(FIRST,"NEEDS_RECHECK");
                    require(earlier.generation() == 1);
                    olderClaimed.countDown();
                    require(winnerCommitted.await(10,TimeUnit.SECONDS));
                    return store.apply(earlier,new CustomerInquiryVerificationStore.Change("REJECTED","2",VERIFIED.plusSeconds(1)));
                });
                require(olderClaimed.await(10,TimeUnit.SECONDS));
                var newest = store.claim(FIRST,"NEEDS_RECHECK");
                require(newest.generation() == 2);
                require(store.apply(newest,new CustomerInquiryVerificationStore.Change("CONFIRMED","3",VERIFIED.plusSeconds(2))));
                winnerCommitted.countDown();
                require(!late.get(10,TimeUnit.SECONDS));
            } finally {
                winnerCommitted.countDown();
                workers.shutdownNow();
            }
            var closed = store.claim(FIRST+1,"NEEDS_RECHECK");
            jdbc.update("UPDATE customer_listing_inquiry SET status='CLOSED' WHERE id=?",FIRST+1);
            require(!store.apply(closed,new CustomerInquiryVerificationStore.Change("CONFIRMED","2",VERIFIED.plusSeconds(1))));
            require(store.claim(FIRST+1,"NEEDS_RECHECK") == null);
            var moved = store.claim(FIRST+2,"NEEDS_RECHECK");
            // 确定性演习：另一个已提交的来源变动先到，即使代次仍相同也不能覆盖原关联。
            jdbc.update("UPDATE customer_listing_inquiry SET listing_id=2,owner_user_id=105,broker_id=403,checked_listing_version='4' WHERE id=?",FIRST+2);
            require(!store.apply(moved,new CustomerInquiryVerificationStore.Change("CONFIRMED","2",VERIFIED.plusSeconds(1))));
        }
        List<String> rows = jdbc.queryForList("""
                SELECT CONCAT_WS(':',status,validation_state,checked_listing_version,listing_id,owner_user_id,broker_id,verification_generation)
                FROM customer_listing_inquiry WHERE id BETWEEN ? AND ? ORDER BY id
                """, String.class,FIRST,FIRST+2);
        require(rows.equals(List.of("OPEN:CONFIRMED:3:1:103:401:2","CLOSED:NEEDS_RECHECK:1:1:103:401:1",
                "OPEN:NEEDS_RECHECK:4:2:105:403:1")));
        System.out.println("INQUIRY_VERIFICATION_CAS_NATIVE_" + args[1].toUpperCase(java.util.Locale.ROOT) + "_ORDERED_NO_BUSINESS_OVERWRITE_OK");
    }

    private static void require(boolean truth) {
        if (!truth) throw new IllegalStateException("咨询复查结果不符合原代次和最新业务边界");
    }
}
