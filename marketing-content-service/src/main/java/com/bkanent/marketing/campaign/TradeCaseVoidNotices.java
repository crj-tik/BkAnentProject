package com.bkanent.marketing.campaign;

import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Instant;

import static com.bkanent.common.rpc.AuthorizedNotificationPermit.*;

@Component
@ConditionalOnProperty(name="marketing.publication.completed-case-site.enabled",havingValue="true")
class TradeCaseVoidNotices {
    @DubboReference(check=false,timeout=3000,retries=0)
    private AuthPermissionRpcService permissions;
    @DubboReference(check=false,timeout=3000,retries=0)
    private NotificationRpcService notices;
    private final JdbcTemplate jdbc;
    private final TradeCaseSiteDisplay displays;
    private final TradeCaseListingStatusClient listings;
    private final TransactionTemplate tx;
    private final String keyId;
    private final PrivateKey key;
    private String cursor="";
    TradeCaseVoidNotices(JdbcTemplate jdbc,TradeCaseSiteDisplay displays,TradeCaseListingStatusClient listings,
                        PlatformTransactionManager manager,
                        @Value("${marketing.publication.completed-case-site.notice-key-id:marketing-content-service-current}") String keyId,
                        @Value("${marketing.publication.completed-case-site.notice-private-key-file:}") String keyFile){
        this.jdbc=jdbc;this.displays=displays;this.listings=listings;this.tx=new TransactionTemplate(manager);
        if(keyFile.isBlank()||!keyId.matches("[A-Za-z0-9._-]{1,96}"))
            throw new IllegalStateException("成交作废站内提醒缺独立通知签名配置");
        this.keyId=keyId;this.key=ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile));
    }
    @Scheduled(fixedDelayString="${marketing.publication.completed-case-site.notice-interval-ms:10000}")
    synchronized void run(){
        var rows=jdbc.query("SELECT "+TradeCaseSiteDisplay.COLUMNS+"""
                FROM marketing_trade_case_site_display WHERE notice_id IS NULL AND display_id>?
                ORDER BY display_id LIMIT 20
                """,(r,n)->TradeCaseSiteDisplay.readRow(r),cursor);
        if(rows.isEmpty()){cursor="";return;}
        for(var d:rows){
            cursor=d.id();
            try { deliver(d); }
            catch(RuntimeException failure) {
                // 留待下一轮以同一确切对象重核；不记录正文、图片、身份签名或下游异常正文。
                org.slf4j.LoggerFactory.getLogger(TradeCaseVoidNotices.class).debug("成交作废提醒暂未取得原站内回执");
            }
        }
    }
    private void deliver(TradeCaseSiteDisplay.Display d){
        var fact=listings.status(d.company(),d.author(),d.source());
        if(!"VOID".equals(fact.state())||d.shown()>fact.recordedMs())return;
        tx.executeWithoutResult(s->displays.verifyNotice(d));
        if(!permissions.mayReceiveMarketingRightsLoss(d.publisher(),d.department(),CampaignAuthorizationService.PLAN_CONFIRM))return;
        long now=Instant.now().getEpochSecond();
        var permit=AuthorizedNotificationPermitSignature.sign(new AuthorizedNotificationPermit("marketing-content-service",keyId,
                TRADE_CASE_VOID_OPERATION,d.publisher(),TRADE_CASE_VOID_SCENE,TRADE_CASE_VOID_TITLE,TRADE_CASE_VOID_CONTENT,
                TRADE_CASE_VOID_PREFIX+d.department()+":"+d.id()+":"+d.publisher(),now,now+30,
                AuthorizedNotificationPermitSignature.payloadHash(TRADE_CASE_VOID_SCENE,TRADE_CASE_VOID_TITLE,TRADE_CASE_VOID_CONTENT),null),key);
        // 只持久登记 Notification 的原回执；请求中断重试相同键，不重复通知，不改变原展示。
        Long receipt=notices.sendAuthorizedTradeCaseVoid(permit);
        if(receipt!=null&&receipt>0)jdbc.update("""
            UPDATE marketing_trade_case_site_display SET void_confirmation_id=?,notice_id=?
            WHERE display_id=? AND publisher_id=? AND snapshot_hash=? AND notice_id IS NULL
            """,fact.confirmationId(),receipt,d.id(),d.publisher(),d.snapshot());
    }
}
