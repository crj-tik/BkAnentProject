package com.bkanent.listing.rag;

import com.bkanent.auth.authorization.SalesRateAuthFixture;
import com.bkanent.business.sales.Sales41PlatformReportHarness;
import com.bkanent.common.authz.*;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.*;
import com.bkanent.listing.service.*;
import com.bkanent.listing.service.Sales41ListingProjectionStore;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.math.BigDecimal;
import static com.bkanent.auth.authorization.SalesRateAuthFixture.*;
import static com.bkanent.listing.rag.SalesRateComposedAcceptance.*;
import static com.bkanent.listing.rag.SalesRefundComposedAcceptance.*;
import static org.junit.jupiter.api.Assertions.*;

/** 两个独立JVM：真实写入同一持久H2库，重开不补种，恢复业务回执、收件调度和未确认的MQ发送。 */
public final class Sales42ColdRestartAcceptance {
    private static final String MONTH="2026-11",REFUND_MONTH="2026-12";
    private static void metrics(JsonNode report,long signed,long completed,String gross,String refund,String net){
        var m=report.path("metrics");
        assertEquals(2,report.path("ruleVersion").asInt(),report.toString());
        assertEquals(signed,m.path("signedCount").asLong(-1));assertEquals(completed,m.path("completedCount").asLong(-1));
        for(var amount:Map.of("grossConfirmedCommissionYuan",gross,"confirmedRefundYuan",refund,"netConfirmedCommissionYuan",net,"confirmedCommissionYuan",net).entrySet())
            assertEquals(0,new BigDecimal(amount.getValue()).compareTo(new BigDecimal(m.path(amount.getKey()).asText())),m.toString());
    }
    private static JsonNode company(Sales41PlatformReportHarness h)throws Exception{return h.stored(COMPANY,MONTH,"COMPANY",COMPANY);}
    private static JsonNode sellerReport(Sales41PlatformReportHarness h)throws Exception{return h.stored(COMPANY,MONTH,"PERSONAL",SELLER);}
    private static long count(JdbcTemplate jdbc,String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    private static void prepare(Path state)throws Exception{
        assertFalse(Files.exists(state.resolve("checkpoint.json")));
        var fixture=new SalesRateAuthFixture(true,true,state,false);
        try(var nativeAuth=new NativeAuth(fixture);var f=new Flow(fixture,nativeAuth.auth,state.resolve("listing-db"))){
            f.install("20261228_listing_sales_report_projection");
            try(var source=new Sales41ListingProjectionStore(f.j,f.base.tx.getTransactionManager(),f.terms,KEY_ID,fixture.authority,fixture.reportKey,
                       fixtureKey(state,"listing",false));
                var h=new Sales41PlatformReportHarness(nativeAuth.auth,fixture,nativeAuth.service.getApplication(),
                    source.provider,source.keys,source.keyId,source::dispatcher,state.resolve("platform-db"),false,true)){
                var empty=h.current(COMPANY_READER,MONTH,"COMPANY");metrics(empty,0,0,"0","0","0");
                var dec=h.current(COMPANY_READER,REFUND_MONTH,"COMPANY");metrics(dec,0,0,"0","0","0");
                h.current(SELLER,MONTH,"PERSONAL");h.current(BUYER,MONTH,"PERSONAL");
                h.current(MANAGER_A,MONTH,"STORE");h.current(MANAGER_B,MONTH,"STORE");
                var original=originalCompleted(f);h.deliverAllPending();
                var beforeVoid=company(h);metrics(beforeVoid,1,1,"6000","0","6000");
                startVoid(f,original);h.deliverOne(SalesBusinessEvent.Kind.TRANSFER_VOIDED);
                var voided=company(h);metrics(voided,0,0,"6000","0","6000");
                var sellerVoided=sellerReport(h);metrics(sellerVoided,0,0,"3000","0","3000");
                var buyerVoided=h.stored(COMPANY,MONTH,"PERSONAL",BUYER);
                var side=original.sellerSide();
                var refund=refundHttp(f);var http=refund.http();
                var request=f.post(http,SELLER,newRequestPath(side),requestBody(side,"1000.00",id("sales42-refund-apply")));
                String root=refPath(request);
                // 尚无经理批准：即使持本人登记权限也不能越过独立审批，不调用外部核实。
                var illegal=actualBody(side,request,"1000.00",id("sales42-unapproved-actual"));
                f.deny(http,SELLER,"POST",root+"/actual/v1",illegal,409);assertEquals(0,refund.verificationCalls().get());
                var approval=f.post(http,MANAGER_A,root+"/decision/v1",decisionBody(request,id("sales42-refund-approval"),true));
                assertEquals("APPROVED",approval.path("status").asText());assertEquals(0,f.countEvent("COMMISSION_REFUNDED"));
                var actual=actualBody(side,approval,"1000.00",id("sales42-real-actual"));
                var receipt=f.post(http,SELLER,root+"/actual/v1",actual);
                assertEquals("CONFIRMED",receipt.path("status").asText());assertEquals("ACTUAL_REFUND_CONFIRMED",receipt.path("kind").asText());
                assertEquals(1,refund.verificationCalls().get());assertEquals(1,f.countEvent("COMMISSION_REFUNDED"));
                var bytes=h.suspendAndReceiveWithoutProducerAck(SalesBusinessEvent.Kind.COMMISSION_REFUNDED);
                var event=JSON.readValue(bytes,SalesBusinessEvent.Event.class);
                assertEquals(receipt.path("decisionId").asText(),event.factRef());assertEquals(List.of(MONTH),event.months());
                assertEquals("RETRY_PENDING",f.j.queryForObject("SELECT state FROM listing_sales_event_outbox WHERE event_id=?",String.class,event.eventId()));
                assertEquals("PENDING",h.inboxState(event.eventId()));assertEquals(voided,company(h));
                // 权限撤销也必须经历冷重开，不能重种默认角色来假装恢复。
                fixture.revoke(SELLER,SalesReportScopeReceipt.OWN);h.deny(SELLER,MONTH,"PERSONAL",sellerVoided.path("version").asLong());
                var checkpoint=JSON.createObjectNode();
                checkpoint.put("pid",ProcessHandle.current().pid());
                checkpoint.put("signingId",original.signingId());checkpoint.put("completionId",original.completionId());
                checkpoint.put("sellerCommissionId",side.path("commissionId").asText());checkpoint.put("buyerCommissionId",original.buyerSide().path("commissionId").asText());
                checkpoint.put("eventId",event.eventId());checkpoint.put("refundRoot",root);
                checkpoint.set("beforeVoid",beforeVoid);checkpoint.set("voided",voided);checkpoint.set("sellerVoided",sellerVoided);
                checkpoint.set("buyerVoided",buyerVoided);checkpoint.set("dec",dec);checkpoint.set("actualBody",JSON.valueToTree(actual));
                checkpoint.set("actualReceipt",receipt);
                checkpoint.put("inboxCount",h.inboxCount());checkpoint.put("versionCount",h.versionCount());checkpoint.put("reportCount",h.reportCount());
                Files.write(state.resolve("unacked.event"),bytes,StandardOpenOption.CREATE_NEW);
                JSON.writeValue(state.resolve("checkpoint.json").toFile(),checkpoint);
                assertEquals(6,f.count("listing_sales_event_outbox"));
                System.out.println("SALES42_COLD_PREPARE_COMMITTED_ACTUAL_REFUND_ACK_LOST_PLATFORM_PENDING_OK");
            }
        }
        System.out.println("SALES42_COLD_FIRST_PROCESS_EXIT_READY");
    }
    private static MockMvc controller(SalesRateAuthFixture fixture,Object... controllers){
        var props=new ListingAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID,ServiceIdentityCrypto.encodePublicKey(fixture.authority.getPublic())));
        return MockMvcBuilders.standaloneSetup(controllers).setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(props)).build();
    }
    private static JsonNode request(MockMvc http,SalesRateAuthFixture fixture,AuthAuthorizationRpcService auth,
            long actor,String method,String path,JsonNode body)throws Exception{
        var response=http.perform(signed(auth,fixture,actor,method,path,body==null?"":JSON.writeValueAsString(body))).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());
        var envelope=JSON.readTree(response.getContentAsString());assertTrue(envelope.path("success").asBoolean(),envelope.toString());
        return envelope.path("data");
    }
    private static void recover(Path state)throws Exception{
        var checkpoint=JSON.readTree(state.resolve("checkpoint.json").toFile());
        assertNotEquals(checkpoint.path("pid").asLong(),ProcessHandle.current().pid(),"必须为另一真实JVM");
        for(String name:List.of("auth-db","listing-db","platform-db"))assertTrue(Files.size(state.resolve(name+".mv.db"))>0);
        var fixture=new SalesRateAuthFixture(true,true,state,true);
        var ds=new DriverManagerDataSource("jdbc:h2:file:"+state.resolve("listing-db").toAbsolutePath()+";MODE=MySQL;DB_CLOSE_DELAY=-1;IFEXISTS=TRUE","sa","");
        var j=new JdbcTemplate(ds);var tx=new DataSourceTransactionManager(ds);
        var terms=new ListingCommissionTerms(j);ReflectionTestUtils.setField(terms,"freezeEnabled",true);
        ListingCommissionAuthority original=new ListingCommissionAuthority(){
            @Override public Handler currentHandler(Target t){return new Handler(t.originalActor(),t.originalBroker());}
            @Override public Handler currentRefundHandler(Target t,boolean write){return currentHandler(t);}
        };
        var beans=new StaticListableBeanFactory(Map.of("originalHandler",original));
        var ledger=new ListingCommissionService(j,tx,terms,beans.getBeanProvider(ListingCommissionAuthority.class),beans.getBeanProvider(ListingCommissionManagerAuthority.class));
        var outbox=new ListingSalesEventOutbox(j,JSON,new ListingSalesFactsService(j,tx,terms));ReflectionTestUtils.setField(ledger,"salesEvents",outbox);
        try(var nativeAuth=new NativeAuth(fixture);
            var source=new Sales41ListingProjectionStore(j,tx,terms,KEY_ID,fixture.authority,fixture.reportKey,fixtureKey(state,"listing",true));
            var h=new Sales41PlatformReportHarness(nativeAuth.auth,fixture,nativeAuth.service.getApplication(),source.provider,source.keys,source.keyId,
                source::dispatcher,state.resolve("platform-db"),true,false)){
            // 在新的调度器启动前直接读持久库，从真实原事实/回执证明不是新种或GET重算。
            assertEquals(1,count(j,"listing_signing_registration"));assertEquals(1,count(j,"listing_transfer_completion"));assertEquals(1,count(j,"listing_transfer_void_confirmation"));
            assertEquals(2,count(j,"listing_commission_side"));assertEquals(1,count(j,"listing_commission_refund_actual"));assertEquals(6,count(j,"listing_sales_event_outbox"));
            assertEquals(checkpoint.path("signingId").asText(),j.queryForObject("SELECT signing_id FROM listing_signing_registration",String.class));
            assertEquals(checkpoint.path("completionId").asText(),j.queryForObject("SELECT completion_id FROM listing_transfer_completion",String.class));
            var eventId=checkpoint.path("eventId").asText();assertEquals("RETRY_PENDING",j.queryForObject("SELECT state FROM listing_sales_event_outbox WHERE event_id=?",String.class,eventId));
            assertEquals("PENDING",h.inboxState(eventId));assertEquals(checkpoint.path("voided"),company(h));
            assertEquals(checkpoint.path("inboxCount").asLong(),h.inboxCount());assertEquals(checkpoint.path("versionCount").asLong(),h.versionCount());
            // 重新认证真实用户，旧撤权仍生效；公司历史可读。
            h.deny(SELLER,MONTH,"PERSONAL",null);h.deny(SELLER,MONTH,"PERSONAL",checkpoint.path("sellerVoided").path("version").asLong());
            assertEquals(checkpoint.path("beforeVoid"),h.historic(COMPANY_READER,MONTH,"COMPANY",checkpoint.path("beforeVoid").path("version").asLong()));
            var fee=controller(fixture,new ListingCommissionController(ledger));
            var seller=request(fee,fixture,nativeAuth.auth,SELLER,"GET","/listings/commissions/"+checkpoint.path("sellerCommissionId").asText()+"/v1",null);
            assertEquals(checkpoint.path("sellerCommissionId").asText(),seller.path("commissionId").asText());assertEquals("CONFIRMED",seller.path("status").asText());
            assertTrue(seller.path("completionVoided").asBoolean());
            var month=request(fee,fixture,nativeAuth.auth,SELLER,"GET","/listings/commissions/mine/months/2026-11/v1",null);
            money(month,"grossConfirmedAmountYuan","3000.00");money(month,"confirmedRefundAmountYuan","1000.00");money(month,"netConfirmedAmountYuan","2000.00");
            // 真实退款客户端仍需授权，恢复同一原键回执不能再调用外部核实或生成另一笔已退事实。
            var client=new ListingCommissionRefundAuthClient(nativeAuth.auth::checkListingCommissionRefundScope,REFUND_KEY,fixture.refundKey.getPrivate(),
                    Map.of(KEY_ID,fixture.authority.getPublic()),Clock.systemUTC());
            var calls=new AtomicInteger();
            var mock=new ListingCommissionRefundVerification.IsolatedSimulation(Clock.systemUTC());
            ListingCommissionRefundVerification external=new ListingCommissionRefundVerification(){
                @Override public SourceKind sourceKind(){return mock.sourceKind();}
                @Override public Receipt query(Query q){calls.incrementAndGet();return mock.query(q);}
            };
            var refundBeans=new StaticListableBeanFactory(Map.of("nativeRefundAuth",client,"external",external));
            var refunds=new ListingCommissionRefundService(j,tx,ledger,refundBeans.getBeanProvider(ListingCommissionRefundAuthority.class),outbox,refundBeans.getBeanProvider(ListingCommissionRefundVerification.class));
            var refundHttp=controller(fixture,new ListingCommissionRefundController(refunds));
            var replay=request(refundHttp,fixture,nativeAuth.auth,SELLER,"POST",checkpoint.path("refundRoot").asText()+"/actual/v1",checkpoint.path("actualBody"));
            assertEquals(checkpoint.path("actualReceipt"),replay);assertEquals(0,calls.get());assertEquals(1,count(j,"listing_commission_refund_actual"));assertEquals(6,count(j,"listing_sales_event_outbox"));
            System.out.println("SALES42_COLD_REOPEN_REAL_DB_HISTORY_AUTH_REVOKED_RECEIPT_NO_REPEAT_OK");
            // 真实后台恢复已ACK收件，不经新的用户GET触发计算。再重投源端失ACK消息，字节和事件标识完全相同。
            h.recoverPending();var report=company(h);metrics(report,0,0,"6000","1000","5000");
            assertTrue(report.path("version").asLong()>checkpoint.path("voided").path("version").asLong());
            metrics(sellerReport(h),0,0,"3000","1000","2000");
            assertEquals(checkpoint.path("buyerVoided"),h.stored(COMPANY,MONTH,"PERSONAL",BUYER));
            assertEquals(checkpoint.path("dec"),h.stored(COMPANY,REFUND_MONTH,"COMPANY",COMPANY));
            h.resendRecovered(eventId,Files.readAllBytes(state.resolve("unacked.event")));
            assertEquals("SENT",j.queryForObject("SELECT state FROM listing_sales_event_outbox WHERE event_id=?",String.class,eventId));
            assertEquals(report,company(h));assertEquals(checkpoint.path("reportCount").asLong(),h.reportCount());
            fixture.grant(SELLER,SalesReportScopeReceipt.OWN);
            assertEquals(checkpoint.path("sellerVoided"),h.historic(SELLER,MONTH,"PERSONAL",checkpoint.path("sellerVoided").path("version").asLong()));
            assertEquals(checkpoint.path("voided"),h.historic(COMPANY_READER,MONTH,"COMPANY",checkpoint.path("voided").path("version").asLong()));
            assertEquals(report,h.current(COMPANY_READER,MONTH,"COMPANY"));
            System.out.println("SALES42_COLD_PENDING_WORKER_OUTBOX_RETRY_EXACT_BYTES_ORIGINAL_MONTH_NO_DUPLICATE_OK");
        }
        System.out.println("SALES42_COLD_SECOND_PROCESS_RECOVERY_OK");
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=2)throw new IllegalArgumentException("prepare/recover 与独立临时目录必填");
        Path state=Path.of(args[1]).toAbsolutePath();
        if(!Files.isDirectory(state))throw new IllegalArgumentException("缺少独立临时目录");
        System.out.println("SALES42_COLD_"+args[0].toUpperCase(Locale.ROOT)+"_PID="+ProcessHandle.current().pid());
        switch(args[0]){
            case "prepare" -> prepare(state);
            case "recover" -> recover(state);
            default -> throw new IllegalArgumentException("未知冷重启阶段");
        }
    }
}
