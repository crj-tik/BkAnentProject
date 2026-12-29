package com.bkanent.business.sales;

import com.bkanent.auth.authorization.SalesReportAuthFixture;
import com.bkanent.auth.authorization.SalesReportAuthFixture.Actor;
import com.bkanent.business.sales.security.SalesReportAccessClient;
import com.bkanent.business.sales.security.SalesReportAccess;
import com.bkanent.common.sales.SalesReportFacts;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.sales.SalesBusinessEvent.Event;
import com.bkanent.common.sales.SalesBusinessEvent.Kind;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import com.bkanent.listing.service.ListingSalesEventDispatcher;
import com.bkanent.business.config.AnalyticsAuthorizationProperties;
import com.bkanent.business.security.BusinessAuthorizationIngressFilter;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingSalesFactsRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.service.SalesReportListingFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static com.bkanent.listing.service.SalesReportListingFixture.*;
import static com.bkanent.common.authz.SalesReportScopeReceipt.*;
import static org.junit.jupiter.api.Assertions.*;

/** 三个独立授权签名根、真实 Auth 与 Listing 环回 RPC、真实 Platform HTTP 入口和独立 H2。 */
public final class SalesReportComposedAcceptance {
    private static final String BASE="/platform-operations/analytics/sales-reports/v1";
    private static final String PLATFORM="platform-operations-service",LISTING="listing-master-service";
    private static final String SIGN="2026-11",COMP="2026-12";
    private static final long MANAGER=113,ADMIN=115,OUTSIDE=119,NONBROKER=117;
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    private static long epoch(String value){return Instant.parse(value).toEpochMilli();}
    private static String nonce(){var bytes=new byte[32];new SecureRandom().nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    static MockHttpServletRequestBuilder signed(AuthAuthorizationRpcService auth,SalesReportAuthFixture fx,KeyPair gateway,
            long actor,String audience,String method,String path,String content){
        URI uri=URI.create(path);String token=fx.token(actor);byte[] body=content.getBytes(StandardCharsets.UTF_8);
        long now=Instant.now().getEpochSecond();String hash=AuthzCanonicalHash.bodyHash(body);
        var b=new RequestBinding("gateway",audience,method,uri.getPath(),uri.getPath(),AuthzWireCodec.parseQuery(uri.getRawQuery()),
            UUID.randomUUID().toString(),null,null,hash,hash,nonce(),now,now+60);
        var p=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,b.requestId(),
                AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+60,AuthzContract.ALGORITHM,"sales32-gateway",null),gateway.getPrivate());
        var a=auth.resolveRequestAuthorization(token,b,p);
        var builder=request(HttpMethod.valueOf(method),uri).header("Authorization","Bearer "+token)
            .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
            .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(a));
        if(body.length!=0)builder.contentType(MediaType.APPLICATION_JSON).content(body);
        return builder;
    }
    private static JsonNode ok(MockMvc http,MockHttpServletRequestBuilder request)throws Exception{
        var response=http.perform(request).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());var result=JSON.readTree(response.getContentAsString());
        assertTrue(result.path("success").asBoolean(),result.toString());return result.path("data");
    }
    private static String month(String month,String scope){return BASE+"/months/"+month+"?scope="+scope;}
    private static void metrics(JsonNode report,Long signed,String price,Long completed,String commission){
        var data=report.path("metrics");if(signed==null)assertTrue(data.path("signedCount").isNull(),data.toString());else assertEquals(signed.longValue(),data.path("signedCount").asLong());
        if(price==null)assertTrue(data.path("signedAmountYuan").isNull(),data.toString());else assertEquals(0,new BigDecimal(price).compareTo(new BigDecimal(data.path("signedAmountYuan").asText())));
        if(completed==null)assertTrue(data.path("completedCount").isNull(),data.toString());else assertEquals(completed.longValue(),data.path("completedCount").asLong());
        if(commission==null)assertTrue(data.path("confirmedCommissionYuan").isNull(),data.toString());else assertEquals(0,new BigDecimal(commission).compareTo(new BigDecimal(data.path("confirmedCommissionYuan").asText())));
    }
    private static JsonNode change(JsonNode report,String deal){
        for(JsonNode c:report.path("changeRefs"))if(c.path("dealRef").asText().equals(deal))return c;
        throw new AssertionError("缺少确切交易变更来源: "+report);
    }
    private record Registered(String key,String ref,String sourceKey,long version){}
    private static Registered registered(JdbcTemplate jdbc,String month,String scope,long ref){
        var rows=jdbc.query("""
            SELECT h.scope_key,r.projection_ref,r.projection_scope_key,h.latest_version FROM business_sales_report_head h
             JOIN business_sales_report_refresh r ON r.scope_key=h.scope_key
            WHERE h.business_month=? AND h.scope_kind=? AND h.scope_ref=?
            """,(rs,n)->new Registered(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4)),month,scope,ref);
        assertEquals(1,rows.size());return rows.get(0);
    }
    private static JsonNode stored(JdbcTemplate jdbc,Registered registration)throws Exception{
        return JSON.readTree(jdbc.queryForObject("""
             SELECT v.report_json FROM business_sales_report_head h JOIN business_sales_report_version v
               ON v.scope_key=h.scope_key AND v.version_no=h.latest_version WHERE h.scope_key=?
            """,String.class,registration.key()));
    }
    static void installPlatformReportSchema(JdbcTemplate jdbc)throws Exception{
        for(String name:List.of("20261228_platform_sales_report_versions","20261228_platform_sales_business_events")){
            String ddl=Files.readString(Path.of("../sql/migrations/"+name+".sql")).split("-- mysql-index",2)[0]
                    .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ENGINE=InnoDB[^;]*","");
            for(String statement:ddl.split(";(?=\\n|$)"))if(!statement.isBlank())jdbc.execute(statement);
        }
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_sales_event_registered_period ON business_sales_report_head(company_id,business_month,scope_key)");
    }
    private static int count(JdbcTemplate jdbc,String sql,Object...args){return jdbc.queryForObject(sql,Integer.class,args);}
    private static long eventEpoch(JdbcTemplate jdbc,String month,long company){
        var rows=jdbc.queryForList("SELECT generation FROM business_sales_report_event_clock WHERE company_id=? AND business_month=?",Long.class,company,month);
        return rows.isEmpty()?0:rows.get(0);
    }
    private static void waitFor(java.util.function.BooleanSupplier condition,String message)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(!condition.getAsBoolean()){
            if(System.nanoTime()>until)throw new AssertionError(message);
            Thread.sleep(30);
        }
    }
    private static void drained(JdbcTemplate jdbc)throws Exception{
        waitFor(()->count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_inbox WHERE state='PENDING'")==0
                &&count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_task WHERE requested_generation>processed_generation")==0,
                "真实事件工作队列未排空");
    }
    private static final class BackgroundPause {
        final String ref;volatile long expires;final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        BackgroundPause(String ref){this.ref=ref;}
    }
    private static final class AccessProbe implements SalesReportAccess{
        private final SalesReportAccess actual;
        final Queue<String> reads=new ConcurrentLinkedQueue<>();
        final AtomicReference<BackgroundPause> pause=new AtomicReference<>();
        private AccessProbe(SalesReportAccess actual){this.actual=actual;}
        @Override public SalesReportScopeReceipt authorize(String month,Scope scope){return actual.authorize(month,scope);}
        @Override public SalesReportFacts.Reply read(SalesReportScopeReceipt scope){return actual.read(scope);}
        @Override public RegisteredRead readRegistered(String ref,String scopeKey,String month){
            reads.add(ref);
            var answered=actual.readRegistered(ref,scopeKey,month);
            var hold=pause.get();
            if(hold!=null&&hold.ref.equals(ref)&&pause.compareAndSet(hold,null)){
                // 真实旧来源已经返回才控制响应顺序，不伪造来源数据或授权。
                hold.expires=answered.expiresAtEpochSecond();hold.entered.countDown();
                try{if(!hold.release.await(4,TimeUnit.SECONDS))throw new IllegalStateException("受控回执顺序等待超时");}
                catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new IllegalStateException(stopped);}
            }
            return answered;
        }
    }
    private static AnnotationConfigApplicationContext scheduler(SalesReportAccess source,SalesReportRepository repository){
        var c=new AnnotationConfigApplicationContext();
        c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("sales32-event-isolated-clock",Map.of(
            "platform-operations.sales.enabled","true","platform-operations.sales.queue-delay-ms","100")));
        c.register(SalesReportSchedulingConfiguration.class);
        c.registerBean(SalesReportRefreshWorker.class,()->new SalesReportRefreshWorker(source,repository));
        c.refresh();return c;
    }
    /** 真实生产适配器构造的消息。仅合成网络边界：受控发送回执、投递顺序和重投；不宣称Broker ACK真实。 */
    private static final class ControlledWire{
        final Map<String,List<MessageExt>> messages=new LinkedHashMap<>();
        String loseAck;
        SendResult send(Message message){
            try{
                assertEquals(SalesBusinessEvent.TOPIC,message.getTopic());
                assertEquals("LISTING",message.getTags());
                var event=JSON.readValue(message.getBody(),Event.class);
                assertEquals(event.eventId(),message.getKeys());
                var capture=new MessageExt();capture.setTopic(message.getTopic());capture.setTags(message.getTags());capture.setKeys(message.getKeys());
                capture.setBody(message.getBody().clone());capture.setMsgId(UUID.randomUUID().toString());
                messages.computeIfAbsent(event.eventId(),ignored->new ArrayList<>()).add(capture);
                var status=event.eventId().equals(loseAck)?SendStatus.FLUSH_DISK_TIMEOUT:SendStatus.SEND_OK;
                if(event.eventId().equals(loseAck))loseAck=null;
                return new SendResult(status,capture.getMsgId(),capture.getMsgId(),new MessageQueue(message.getTopic(),"controlled-no-broker",0),0);
            }catch(Exception failure){throw new IllegalStateException(failure);}
        }
        MessageExt message(String eventId){return messages.get(eventId).get(0);}
        Event payload(String eventId)throws Exception{return JSON.readValue(message(eventId).getBody(),Event.class);}
        ConsumeConcurrentlyStatus deliver(MessageListenerConcurrently listener,String eventId){return listener.consumeMessage(List.of(message(eventId)),null);}
        void deliverAll(MessageListenerConcurrently listener){for(String id:messages.keySet())assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,deliver(listener,id));}
    }
    private static MessageListenerConcurrently listener(SalesReportRepository repository,SalesReportRefreshWorker worker,
            ExecutorService executor,KeyPair listing)throws Exception{
        // 调用实际消费者注册配置拿到真实监听器，但明确不启动消费者，不使用网络或外部Broker。
        var config=new SalesReportEventConsumerConfiguration();
        var client=config.salesBusinessEventListener(repository,JSON,worker,executor,"127.0.0.1:1","sales32-controlled-no-broker",
                "sales32-listing",ServiceIdentityCrypto.encodePublicKey(listing.getPublic()));
        return (MessageListenerConcurrently)client.getMessageListener();
    }
    private static String event(Kind kind,String ref){return SalesBusinessEvent.deterministicId(kind,ref);}
    private static CallerProof projectionProof(KeyPair platform,String ref,long issue,long expiry){
        return AuthzSignature.sign(new CallerProof(PLATFORM,LISTING,AuthzRpcOperation.READ_LISTING_SALES_REPORT_PROJECTION,UUID.randomUUID().toString(),
            SalesReportFacts.projectionRequestHash(ref),nonce(),issue,expiry,AuthzContract.ALGORITHM,"platform-sales-report-current",null),platform.getPrivate());
    }
    private static int port()throws Exception{try(var s=new ServerSocket(0,1,InetAddress.getByName("::1"))){return s.getLocalPort();}}
    /** 禁止 in-JVM 捷径或注册真实外部服务；核验实际 provider 导出地址仅环回。 */
    static final class Native<T> implements AutoCloseable{
        private final ServiceConfig<T> service;
        private final ReferenceConfig<T> reference;
        final T proxy;
        Native(ApplicationConfig app,Class<T> type,T provider,String group)throws Exception{
            int port=port();var protocol=new ProtocolConfig("dubbo",port);
            service=new ServiceConfig<>();service.setApplication(app);service.setRegistry(new RegistryConfig("N/A"));
            service.setRegister(false);service.setProtocol(protocol);service.setScope("remote");service.setGroup(group);service.setVersion("1.0");
            service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");service.setInterface(type);service.setRef(provider);service.export();
            var url=service.getExportedUrls().stream().filter(u->"dubbo".equals(u.getProtocol())).findFirst().orElseThrow();
            if(!InetAddress.getByName(url.getHost()).isLoopbackAddress()||!InetAddress.getByName(url.getParameter("bind.ip")).isLoopbackAddress())throw new IllegalStateException("native provider not isolated");
            reference=new ReferenceConfig<>();reference.setApplication(app);reference.setRegistry(new RegistryConfig("N/A"));
            reference.setInterface(type);reference.setGroup(group);reference.setVersion("1.0");reference.setInjvm(false);reference.setScope("remote");
            reference.setRetries(0);reference.setTimeout(2500);reference.setCheck(true);reference.setParameters(Map.of("serialization","fastjson2ctor"));
            reference.setUrl("dubbo://[::1]:"+port+"/"+type.getName());proxy=reference.get();
        }
        @Override public void close(){reference.destroy();service.unexport();}
    }
    public static void main(String[] args)throws Exception {
        var kpg=KeyPairGenerator.getInstance("Ed25519");var gateway=kpg.generateKeyPair();var platform=kpg.generateKeyPair();
        var authFixture=new SalesReportAuthFixture(gateway,platform,List.of(
            new Actor(BUYER,BUYER_BROKER,COMPANY,STORE_A,BUSINESS_A,List.of(OWN,RANK,"listing.commission.read.own","listing.commission.confirm.own",
                    ListingCommissionRefundScopeReceipt.READ_OWN,ListingCommissionRefundScopeReceipt.REQUEST_OWN,ListingCommissionRefundScopeReceipt.REGISTER_OWN)),
            new Actor(REFUND_REVIEWER,null,COMPANY,STORE_C,BUSINESS_C,List.of(ListingCommissionRefundScopeReceipt.READ_STORE,ListingCommissionRefundScopeReceipt.REVIEW_STORE)),
            new Actor(SELLER,SELLER_BROKER,COMPANY,STORE_B,BUSINESS_B,List.of(OWN,RANK,"listing.commission.read.own","listing.commission.confirm.own")),
            new Actor(MANAGER,null,COMPANY,STORE_A,BUSINESS_A,List.of(STORE,RANK)),
            new Actor(ADMIN,null,COMPANY,STORE_C,BUSINESS_C,List.of(ALL)),
            new Actor(NONBROKER,null,COMPANY,STORE_A,BUSINESS_A,List.of(RANK)),
            new Actor(OUTSIDE,333L,60,987,1987,List.of(OWN,RANK))
        ));
        var app=new ApplicationConfig("sales32-event-composed-isolated");app.setQosEnable(false);app.setEnableFileCache(false);app.setMetadataServicePort(port());
        try(var listing=new SalesReportListingFixture(authFixture.authority,platform);
            var ar=new Native<>(app,AuthAuthorizationRpcService.class,authFixture.provider,"authorization");
            var lr=new Native<>(app,ListingSalesFactsRpcService.class,listing.provider,"sales-facts")){
            var auth=ar.proxy;
            var earlier=listing.seed(3,true,true,true,"100.00",epoch("2026-10-15T08:00:00Z"),epoch("2026-10-15T09:00:00Z"),epoch("2026-10-31T16:10:00Z"));
            var d1=listing.seed(4,true,true,true,"700.00",epoch("2026-10-31T16:10:00Z"),epoch("2026-11-02T04:00:00Z"),epoch("2026-11-30T16:10:00Z"));
            var d2=listing.seed(5,false,true,false,"300.00",epoch("2026-11-03T09:00:00Z"),epoch("2026-11-03T10:00:00Z"),0);
            var ds=new DriverManagerDataSource("jdbc:h2:mem:platform-sales32-events-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
            var jdbc=new JdbcTemplate(ds);installPlatformReportSchema(jdbc);
            var transactions=new DataSourceTransactionManager(ds);
            var access=new SalesReportAccessClient(auth::checkSalesReportScope,lr.proxy::read,lr.proxy::refreshRegistered,"platform-sales-report-current",platform.getPrivate(),
                    Map.of("sales32-auth",authFixture.authority.getPublic()),Map.of("sales32-listing",listing.keys.getPublic()),Clock.systemUTC());
            var repository=new SalesReportRepository(jdbc,JSON,transactions);
            var probe=new AccessProbe(access);var service=new SalesReportService(access,repository);
            var props=new AnalyticsAuthorizationProperties();props.setEnabled(true);props.setAuthorityPublicKeys(Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(authFixture.authority.getPublic())));
            var http=MockMvcBuilders.standaloneSetup(new SalesReportController(service))
                .setControllerAdvice(new SalesReportExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(new BusinessAuthorizationIngressFilter(props)).build();
            var wire=new ControlledWire();var dispatcher=listing.dispatcher(wire::send);
            var configuration=new SalesReportEventConsumerConfiguration();var executor=configuration.salesBusinessEventKick();
            try(var scheduled=scheduler(probe,repository)){
                var consumer=listener(repository,scheduled.getBean(SalesReportRefreshWorker.class),executor,listing.keys);
                // 原正式事实的出箱、签名和实际监听器均启动；此前没有登记报告，因此事件不得创建任意范围。
                dispatcher.dispatch();assertEquals(5,wire.messages.size());wire.deliverAll(consumer);drained(jdbc);
                assertEquals(0,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_head"));
                assertEquals(0,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_task"));
                assertTrue(probe.reads.isEmpty());

                var nov=ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(SIGN,"COMPANY"),""));
                var dec=ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(COMP,"COMPANY"),""));
                metrics(nov,2L,"1000",1L,"0");metrics(dec,0L,"0",1L,"0");
                var personal=ok(http,signed(auth,authFixture,gateway,BUYER,PLATFORM,"GET",month(SIGN,"PERSONAL"),""));
                metrics(personal,1L,"700",1L,"0");
                var manager=ok(http,signed(auth,authFixture,gateway,MANAGER,PLATFORM,"GET",month(SIGN,"STORE"),""));
                metrics(manager,1L,"700",1L,"0");
                String rank=BASE+"/rankings?month="+SIGN+"&metric=SIGNED_COUNT&limit=25";
                assertEquals(1,ok(http,signed(auth,authFixture,gateway,MANAGER,PLATFORM,"GET",rank,"")).path("items").size());
                var other=ok(http,signed(auth,authFixture,gateway,OUTSIDE,PLATFORM,"GET",month(SIGN,"PERSONAL"),""));
                metrics(other,0L,"0",0L,"0");
                var on=registered(jdbc,SIGN,"COMPANY",COMPANY);var cn=registered(jdbc,COMP,"COMPANY",COMPANY);
                var person=registered(jdbc,SIGN,"PERSONAL",BUYER);var managerReg=registered(jdbc,SIGN,"STORE",STORE_A);
                var outsider=registered(jdbc,SIGN,"PERSONAL",OUTSIDE);
                int registeredReports=count(jdbc,"SELECT COUNT(*) FROM business_sales_report_head"),projections=listing.projectionCount();
                assertEquals(registeredReports,projections);
                // 合成升级前遗留的“已到期”旧字段；这不是触发事实，断言新队列完全忽略旧定时器。
                assertEquals(registeredReports,jdbc.update("UPDATE business_sales_report_refresh SET next_refresh_ms=0"));
                Thread.sleep(350);
                assertTrue(probe.reads.isEmpty(),"没有事件，即使旧定时字段已到期也不得读取全部报告");

                // 新业务已经提交出箱但尚未投递，刷新调度仍必须保持静默。
                var d3=listing.seed(7,false,true,false,"200.00",epoch("2026-11-05T09:00:00Z"),epoch("2026-11-05T10:00:00Z"),0);
                String sign3=event(Kind.SIGNED,d3.signing());
                assertEquals("PENDING",listing.eventState(sign3));
                Thread.sleep(350);assertEquals(nov,stored(jdbc,on));assertTrue(probe.reads.isEmpty());
                wire.loseAck=sign3;dispatcher.dispatch();assertEquals("RETRY_PENDING",listing.eventState(sign3));
                var completed=listing.completeExisting(d3,epoch("2026-12-02T09:00:00Z"));
                dispatcher.dispatch();String completed3=event(Kind.TRANSFER_COMPLETED,completed.completion());
                assertEquals("SENT",listing.eventState(completed3));
                assertEquals(List.of(SIGN,COMP),wire.payload(completed3).months());
                // 真实完成消息先于早期签约消息到达，回读当前确切事实而非按消息增减数字。
                assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(consumer,completed3));drained(jdbc);
                var updatedNov=stored(jdbc,on);var updatedDec=stored(jdbc,cn);
                metrics(updatedNov,3L,"1200",1L,"0");metrics(updatedDec,0L,"0",2L,"0");
                assertFalse(probe.reads.contains(outsider.ref()));assertEquals(other,stored(jdbc,outsider));
                assertEquals(registeredReports,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_head"));
                int inboxBefore=count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_inbox");
                long epochBefore=eventEpoch(jdbc,SIGN,COMPANY);
                assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(consumer,sign3));drained(jdbc);
                assertEquals(updatedNov,stored(jdbc,on));assertEquals(updatedDec,stored(jdbc,cn));
                assertEquals(epochBefore+1,eventEpoch(jdbc,SIGN,COMPANY));
                if("RETRY_PENDING".equals(listing.eventState(sign3)))listing.retryTransportAfterElapsed(sign3);
                dispatcher.dispatch();assertEquals("SENT",listing.eventState(sign3));
                assertTrue(wire.messages.get(sign3).size()>=2);
                assertArrayEquals(wire.messages.get(sign3).get(0).getBody(),wire.messages.get(sign3).get(1).getBody());
                assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,consumer.consumeMessage(List.of(wire.messages.get(sign3).get(1)),null));
                drained(jdbc);assertEquals(inboxBefore+1,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_inbox"));
                assertEquals(epochBefore+1,eventEpoch(jdbc,SIGN,COMPANY));assertEquals(updatedNov,stored(jdbc,on));
                var captured=wire.payload(sign3);
                // 消息体同ID不同内容或非来源公钥签名，不能入账或推动事件版本。
                var wrongKey=SalesBusinessEvent.sign(SalesBusinessEvent.unsigned(captured.kind(),captured.companyId(),
                    captured.factRef(),captured.months(),captured.routingKeys(),captured.recordedAtMs()),"sales32-listing",kpg.generateKeyPair().getPrivate());
                var conflict=SalesBusinessEvent.sign(SalesBusinessEvent.unsigned(captured.kind(),captured.companyId(),
                    captured.factRef(),captured.months(),captured.routingKeys(),captured.recordedAtMs()+1),"sales32-listing",listing.keys.getPrivate());
                for(var rejected:List.of(wrongKey,conflict)){
                    var malformed=new MessageExt();malformed.setTopic(SalesBusinessEvent.TOPIC);malformed.setBody(JSON.writeValueAsBytes(rejected));
                    assertEquals(ConsumeConcurrentlyStatus.RECONSUME_LATER,consumer.consumeMessage(List.of(malformed),null));
                }
                assertEquals(inboxBefore+1,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_inbox"));
                assertEquals(epochBefore+1,eventEpoch(jdbc,SIGN,COMPANY));
                int quiet=probe.reads.size();Thread.sleep(350);assertEquals(quiet,probe.reads.size());
                System.out.println("SALES32_EVENT_CONTROLLED_TRANSPORT_ACK_REDELIVERY_OUT_OF_ORDER_NO_IDLE_SCAN_OK");

                // 真实佣金HTTP：11月完成，12月确认，事件只读取完成原月及该侧原人员/门店，不改变12月。
                String fee="/listings/commissions/"+earlier.buyerFee()+"/confirm/v1";
                String body=JSON.writeValueAsString(Map.of("requestId","native-event-confirm-earlier","expectedVersion",1,"commissionDataHash",listing.feeHash(earlier.buyerFee()),"confirmDecision",true));
                var confirmed=ok(listing.feeHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"POST",fee,body));
                String confirmedRef=confirmed.path("decisionId").asText(),feeEvent=event(Kind.COMMISSION_CONFIRMED,confirmedRef);
                dispatcher.dispatch();assertEquals(List.of(SIGN),wire.payload(feeEvent).months());
                assertFalse(wire.payload(feeEvent).routingKeys().contains(SalesBusinessEvent.personalRoute(COMPANY,SELLER)));
                int epochDec=(int)eventEpoch(jdbc,COMP,COMPANY);
                // 收件落库失败不得ACK；真实生产消息稍后重投。
                jdbc.execute("ALTER TABLE business_sales_report_event_inbox ADD CONSTRAINT ck_fixture_block_event CHECK(event_id<>'"+feeEvent+"')");
                assertEquals(ConsumeConcurrentlyStatus.RECONSUME_LATER,wire.deliver(consumer,feeEvent));
                assertEquals(0,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_inbox WHERE event_id=?",feeEvent));
                assertEquals(updatedNov,stored(jdbc,on));
                jdbc.execute("ALTER TABLE business_sales_report_event_inbox DROP CONSTRAINT ck_fixture_block_event");
                assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(consumer,feeEvent));drained(jdbc);
                var afterFee=stored(jdbc,on);metrics(afterFee,3L,"1200",1L,"1.50");assertEquals(updatedDec,stored(jdbc,cn));
                assertEquals(epochDec,eventEpoch(jdbc,COMP,COMPANY));
                var ref=change(afterFee,earlier.signing()).at("/confirmedCommissionRefs/0");
                assertEquals(confirmedRef,ref.path("confirmationRef").asText());assertEquals(earlier.buyerFee().toString(),ref.path("commissionId").asText());
                assertEquals("BUYER",ref.path("feeSide").asText());
                assertEquals(earlier.completion(),change(afterFee,earlier.signing()).path("completionRef").asText());
                assertEquals(confirmed,ok(listing.feeHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"POST",fee,body)));
                assertEquals(1,wire.messages.get(feeEvent).size());
                metrics(stored(jdbc,person),1L,"700",1L,"1.50");metrics(stored(jdbc,managerReg),1L,"700",1L,"1.50");

                // 12月完成的另一笔真实确认佣金；正式作废后保留该侧已确认金额。
                String feeD1="/listings/commissions/"+d1.buyerFee()+"/confirm/v1";
                String bodyD1=JSON.writeValueAsString(Map.of("requestId","native-event-confirm-d1","expectedVersion",1,"commissionDataHash",listing.feeHash(d1.buyerFee()),"confirmDecision",true));
                var confirmD1=ok(listing.feeHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"POST",feeD1,bodyD1));
                String feeD1Event=event(Kind.COMMISSION_CONFIRMED,confirmD1.path("decisionId").asText());
                dispatcher.dispatch();assertEquals(List.of(COMP),wire.payload(feeD1Event).months());
                assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(consumer,feeD1Event));drained(jdbc);
                var feeDec=stored(jdbc,cn);metrics(feeDec,0L,"0",2L,"10.50");assertEquals(afterFee,stored(jdbc,on));

                // 只在已发生事件的待办上控制失败和到期；原报告不能被假零覆盖。
                String missingProjection=UUID.randomUUID().toString();
                assertEquals(1,jdbc.update("UPDATE business_sales_report_refresh SET projection_ref=? WHERE scope_key=?",missingProjection,on.key()));
                String cancellation=listing.cancel(d2,epoch("2026-12-19T08:00:00Z"));
                String cancelEvent=event(Kind.CANCELLED,cancellation);dispatcher.dispatch();
                assertEquals(List.of(SIGN),wire.payload(cancelEvent).months());
                assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(consumer,cancelEvent));
                waitFor(()->count(jdbc,"SELECT COUNT(*) FROM business_sales_report_event_task WHERE scope_key=? AND last_check_state='SOURCE_UNAVAILABLE'",on.key())==1,
                        "真实事件回算失败未保留待办");
                assertEquals(afterFee,stored(jdbc,on));assertEquals(feeDec,stored(jdbc,cn));
                assertTrue(probe.reads.contains(missingProjection),"必须经过真实签名 Listing RPC 的失效引用拒绝");
                assertEquals(1,jdbc.update("UPDATE business_sales_report_refresh SET projection_ref=? WHERE scope_key=?",on.ref(),on.key()));
                // 重建监听器和实际调度器，推进的仍是原有持久事件任务，而不是周期性报告扫描。
                scheduled.close();executor.shutdown();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));
                assertEquals(1,jdbc.update("UPDATE business_sales_report_event_task SET next_due_ms=0 WHERE scope_key=? AND requested_generation>processed_generation AND lease_token IS NULL",on.key()));
                var recoveredExecutor=configuration.salesBusinessEventKick();
                try(var recovered=scheduler(probe,new SalesReportRepository(jdbc,JSON,transactions))){
                    var recoveredRepository=new SalesReportRepository(jdbc,JSON,transactions);
                    var recoveredConsumer=listener(recoveredRepository,recovered.getBean(SalesReportRefreshWorker.class),recoveredExecutor,listing.keys);
                    drained(jdbc);var cancelled=stored(jdbc,on);metrics(cancelled,2L,"900",1L,"1.50");
                    assertEquals(cancellation,change(cancelled,d2.signing()).path("endRef").asText());assertEquals(feeDec,stored(jdbc,cn));
                    assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(recoveredConsumer,cancelEvent));drained(jdbc);
                    assertEquals(cancelled,stored(jdbc,on));

                    // 作废申请不触发事件。独立确认才精确两原月回读，已确认费用不自动扣。
                    int originalOutboxCount=listing.outboxCount();String proposal=listing.proposeVoid(d1,epoch("2026-12-19T09:00:00Z"));
                    dispatcher.dispatch();assertEquals(originalOutboxCount,listing.outboxCount());Thread.sleep(350);
                    assertEquals(cancelled,stored(jdbc,on));assertEquals(feeDec,stored(jdbc,cn));
                    String voidDecision=listing.confirmVoid(d1,proposal,epoch("2026-12-19T09:01:00Z"));
                    String voidEvent=event(Kind.TRANSFER_VOIDED,voidDecision);dispatcher.dispatch();
                    assertEquals(List.of(SIGN,COMP),wire.payload(voidEvent).months());
                    // 事件回算正在读取本人原店分类时真实调店。新授权重新注册后，旧来源回执不能倒覆盖最新。
                    var hold=new BackgroundPause(person.ref());probe.pause.set(hold);
                    JsonNode moved;
                    try{
                        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(recoveredConsumer,voidEvent));
                        assertTrue(hold.entered.await(8,TimeUnit.SECONDS),"未等到原店真实事件回算");
                        authFixture.changeStore(BUYER,STORE_C);
                        moved=ok(http,signed(auth,authFixture,gateway,BUYER,PLATFORM,"GET",month(SIGN,"PERSONAL"),""));
                        metrics(moved,0L,"0",1L,"1.50");
                        assertEquals(0,moved.at("/currentStoreMetrics/completedCount").asLong());
                        assertEquals(1,moved.at("/otherStoreMetrics/completedCount").asLong());
                        assertNotEquals(person.ref(),registered(jdbc,SIGN,"PERSONAL",BUYER).ref());
                        assertTrue(Instant.now().getEpochSecond()<hold.expires,"应以未失效的真实原店回执验证竞态");
                    }finally{hold.release.countDown();}
                    drained(jdbc);assertEquals(moved,stored(jdbc,person));
                    assertEquals(0,ok(http,signed(auth,authFixture,gateway,MANAGER,PLATFORM,"GET",rank,"")).path("items").size());
                    var voidNov=stored(jdbc,on);var voidDec=stored(jdbc,cn);
                    metrics(voidNov,1L,"200",1L,"1.50");metrics(voidDec,0L,"0",1L,"10.50");
                    assertEquals(voidDecision,change(voidNov,d1.signing()).path("endRef").asText());
                    assertEquals(voidDecision,change(voidDec,d1.signing()).path("endRef").asText());
                    assertEquals(confirmD1.path("decisionId").asText(),change(voidDec,d1.signing()).at("/confirmedCommissionRefs/0/confirmationRef").asText());
                    assertEquals(0,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_head WHERE business_month='2027-01'"));
                    assertEquals(registeredReports,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_head"));
                    assertEquals(projections+1,listing.projectionCount()); // 真正重新授权的本人归店分类是唯一新增投影
                    assertEquals(other,stored(jdbc,outsider));assertFalse(probe.reads.contains(outsider.ref()));

                    // 具有原时点独立签名日店证明的历史合同，原公司缺失。先按现有规则读出未知，不造旧费率。
                    var legacy=listing.legacyCompanyMissing(8,epoch("2026-11-09T08:00:00Z"),epoch("2026-11-09T09:00:00Z"),
                            epoch("2026-12-03T09:00:00Z"),"80.00");
                    assertNull(listing.originalRegisteredCompany(legacy.signing()));
                    var unknownNov=ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(SIGN,"COMPANY"),""));
                    var unknownDec=ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(COMP,"COMPANY"),""));
                    metrics(unknownNov,null,null,1L,"1.50");
                    metrics(unknownDec,0L,"0",null,null);
                    assertTrue(unknownNov.path("unknownReasons").toString().contains("SIGNED_COUNT_SOURCE_UNKNOWN"),unknownNov.toString());
                    assertTrue(unknownDec.path("unknownReasons").toString().contains("COMPLETED_COUNT_SOURCE_UNKNOWN"),unknownDec.toString());
                    int originalRecoveryOutbox=listing.outboxCount();
                    // 执行真实迁移入候选账；运行真实有界恢复任务，原公司由原历史证明恢复，不从现在操作者推断。
                    listing.seedCompanyRecoveryCandidates();assertEquals("PENDING",listing.recoveryState(legacy.signing()));
                    assertEquals(originalRecoveryOutbox,listing.outboxCount());listing.recoverPendingCompany();
                    assertEquals("RECOVERED",listing.recoveryState(legacy.signing()));
                    assertEquals(COMPANY,listing.originalRegisteredCompany(legacy.signing()));
                    assertTrue(listing.recoveryDigest(legacy.signing()).matches("[a-f0-9]{64}"));
                    assertEquals(1,listing.recoveryEventCount(legacy.signing()));
                    assertEquals(originalRecoveryOutbox+1,listing.outboxCount());
                    String sourceRecovered=event(Kind.SOURCE_RECOVERED,legacy.signing());
                    assertEquals("PENDING",listing.eventState(sourceRecovered));
                    Thread.sleep(350);assertEquals(unknownNov,stored(jdbc,on));assertEquals(unknownDec,stored(jdbc,cn));
                    dispatcher.dispatch();assertEquals("SENT",listing.eventState(sourceRecovered));
                    var recoveredMessage=wire.payload(sourceRecovered);
                    assertEquals(COMPANY,recoveredMessage.companyId());assertEquals(legacy.signing(),recoveredMessage.factRef());
                    assertEquals(Kind.SOURCE_RECOVERED,recoveredMessage.kind());assertEquals(List.of(SIGN,COMP),recoveredMessage.months());
                    assertTrue(recoveredMessage.routingKeys().contains(SalesBusinessEvent.storeRoute(COMPANY,STORE_B,BUSINESS_B)));
                    assertTrue(recoveredMessage.routingKeys().contains(SalesBusinessEvent.personalRoute(COMPANY,SELLER)));
                    assertFalse(recoveredMessage.routingKeys().contains(SalesBusinessEvent.companyRoute(60L)));
                    assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(recoveredConsumer,sourceRecovered));drained(jdbc);
                    var recoveredNov=stored(jdbc,on);var recoveredDec=stored(jdbc,cn);
                    metrics(recoveredNov,2L,"280",1L,"1.50");metrics(recoveredDec,0L,"0",2L,null);
                    assertEquals(legacy.completion(),change(recoveredDec,legacy.signing()).path("completionRef").asText());
                    assertTrue(recoveredDec.path("unknownReasons").toString().contains("CONFIRMED_COMMISSION_SOURCE_UNKNOWN"));
                    assertEquals(registeredReports,count(jdbc,"SELECT COUNT(*) FROM business_sales_report_head"));
                    assertEquals(projections+1,listing.projectionCount());assertEquals(other,stored(jdbc,outsider));
                    assertFalse(probe.reads.contains(outsider.ref()));
                    long recoveredEpochNov=eventEpoch(jdbc,SIGN,COMPANY),recoveredEpochDec=eventEpoch(jdbc,COMP,COMPANY);
                    listing.seedCompanyRecoveryCandidates();listing.recoverPendingCompany();dispatcher.dispatch();
                    assertEquals("RECOVERED",listing.recoveryState(legacy.signing()));assertEquals(1,listing.recoveryEventCount(legacy.signing()));
                    assertEquals(originalRecoveryOutbox+1,listing.outboxCount());
                    assertEquals(1,wire.messages.get(sourceRecovered).size());
                    assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(recoveredConsumer,sourceRecovered));drained(jdbc);
                    assertEquals(recoveredEpochNov,eventEpoch(jdbc,SIGN,COMPANY));assertEquals(recoveredEpochDec,eventEpoch(jdbc,COMP,COMPANY));
                    assertEquals(recoveredNov,stored(jdbc,on));assertEquals(recoveredDec,stored(jdbc,cn));
                    assertEquals(unknownNov,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",
                            BASE+"/months/"+SIGN+"/versions/"+unknownNov.path("version").asLong()+"?scope=COMPANY","")));
                    assertEquals(unknownDec,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",
                            BASE+"/months/"+COMP+"/versions/"+unknownDec.path("version").asLong()+"?scope=COMPANY","")));
                    System.out.println("SALES32_SOURCE_RECOVERED_REAL_SIGNED_LEGACY_AND_ORIGINAL_MONTH_EVENT_OK");
                    String oldNov=BASE+"/months/"+SIGN+"/versions/"+nov.path("version").asLong()+"?scope=COMPANY";
                    String oldDec=BASE+"/months/"+COMP+"/versions/"+dec.path("version").asLong()+"?scope=COMPANY";
                    assertEquals(nov,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",oldNov,"")));
                    assertEquals(dec,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",oldDec,"")));
                    // 前案10月签约、11月完成、12月确认；当前经办已调店，退款仍回算原11月原店。
                    long refundVoidAt=System.currentTimeMillis();
                    String earlierVoid=listing.confirmVoid(earlier,listing.proposeVoid(earlier,refundVoidAt),refundVoidAt);
                    dispatcher.dispatch();
                    assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(recoveredConsumer,event(Kind.TRANSFER_VOIDED,earlierVoid)));drained(jdbc);
                    var beforeRefund=stored(jdbc,on);var refundPeriod=stored(jdbc,cn);
                    long beforeRefundVersion=beforeRefund.path("version").asLong();
                    String originalMonthPath="/listings/commissions/mine/months/"+SIGN+"/v1";
                    var mineBefore=ok(listing.feeHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"GET",originalMonthPath,""));
                    assertEquals("1.50",mineBefore.path("grossConfirmedAmountYuan").asText());assertEquals("0.00",mineBefore.path("confirmedRefundAmountYuan").asText());
                    String requestPath="/listings/commissions/"+earlier.buyerFee()+"/refunds/requests/v1";
                    int outboxBeforeRefund=listing.outboxCount();
                    String requestBody=JSON.writeValueAsString(Map.of("requestId","composed-refund-request","expectedCommissionVersion",2,
                         "commissionDataHash",listing.feeHash(earlier.buyerFee()),"dealId",earlier.signing(),"feeSide","BUYER",
                         "requestedAmountYuan","0.60","reason","合成已作废退款"));
                    var requested=ok(listing.refundHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"POST",requestPath,requestBody));
                    String refundRoot="/listings/commission-refunds/"+requested.path("refundRequestId").asText();
                    var approved=ok(listing.refundHttp,signed(auth,authFixture,gateway,REFUND_REVIEWER,LISTING,"POST",refundRoot+"/decision/v1",
                          JSON.writeValueAsString(Map.of("requestId","composed-refund-approval","expectedVersion",1,"refundRequestHash",requested.path("factHash").asText(),"decision","APPROVE"))));
                    // 仅经理批准还未发生实际退款，不得扣减、出箱或改原月历史。
                    dispatcher.dispatch();assertEquals(outboxBeforeRefund,listing.outboxCount());
                    assertEquals(beforeRefund,stored(jdbc,on));assertEquals(refundPeriod,stored(jdbc,cn));
                    var minePending=ok(listing.feeHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"GET",originalMonthPath,""));
                    assertEquals("1.50",minePending.path("netConfirmedAmountYuan").asText());
                    // 经纪人登记实际退回，隔离只读核实后同一业务事务自动确认。
                    String actualBody=JSON.writeValueAsString(Map.of("requestId","composed-refund-actual","expectedVersion",2,
                             "refundApprovalId",approved.path("decisionId").asText(),"expectedCommissionVersion",2,"amountYuan","0.60",
                             "refundedAt",Instant.now().toString(),"evidenceRef","synthetic-proof-35"));
                    var refunded=ok(listing.refundHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"POST",refundRoot+"/actual/v1",actualBody));
                    assertEquals("ACTUAL_REFUND_CONFIRMED",refunded.path("kind").asText());assertEquals("CONFIRMED",refunded.path("status").asText());
                    assertEquals(3,refunded.path("resultingVersion").asInt());
                    var verified=ok(listing.refundHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"GET",refundRoot+"/v1",""));
                    assertEquals("VERIFIED",verified.path("verificationStatus").asText());
                    assertEquals("ISOLATED_SIMULATION",verified.path("verificationSourceKind").asText());
                    assertEquals(3,verified.path("actions").size());
                    String refundEvent=event(Kind.COMMISSION_REFUNDED,refunded.path("decisionId").asText());
                    assertEquals(outboxBeforeRefund+1,listing.outboxCount());
                    assertEquals("PENDING",listing.eventState(refundEvent));assertEquals(beforeRefund,stored(jdbc,on));
                    dispatcher.dispatch();var refundMessage=wire.payload(refundEvent);
                    assertEquals(List.of(SIGN),refundMessage.months());
                    assertEquals(Set.of(SalesBusinessEvent.companyRoute(COMPANY),SalesBusinessEvent.personalRoute(COMPANY,BUYER),
                            SalesBusinessEvent.storeRoute(COMPANY,STORE_A,BUSINESS_A)),Set.copyOf(refundMessage.routingKeys()));
                    assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(recoveredConsumer,refundEvent));drained(jdbc);
                    var net=stored(jdbc,on);assertEquals(beforeRefundVersion+1,net.path("version").asLong());assertEquals(2,net.path("ruleVersion").asInt());
                    assertEquals("1.50",net.at("/metrics/grossConfirmedCommissionYuan").asText());
                    assertEquals("0.60",net.at("/metrics/confirmedRefundYuan").asText());assertEquals("0.90",net.at("/metrics/netConfirmedCommissionYuan").asText());
                    assertEquals("0.90",net.at("/metrics/confirmedCommissionYuan").asText());
                    var refundRef=change(net,earlier.signing()).at("/confirmedRefundRefs/0");
                    assertEquals(refunded.path("decisionId").asText(),refundRef.path("confirmationRef").asText());
                    assertEquals(refunded.path("refundId").asText(),refundRef.path("refundId").asText());
                    assertEquals(3,refundRef.path("refundVersion").asInt());
                    assertEquals(earlier.buyerFee().toString(),refundRef.path("commissionId").asText());
                    assertTrue(refundRef.path("confirmedAt").isTextual());assertFalse(refundRef.has("evidenceRef"));
                    assertFalse(refundRef.has("verificationReceiptHash"));assertFalse(refundRef.has("verificationSource"));
                    assertEquals(net,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",month(SIGN,"COMPANY"),"")));
                    var newMine=ok(listing.feeHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"GET",originalMonthPath,""));
                    assertEquals("1.50",newMine.path("grossConfirmedAmountYuan").asText());assertEquals("0.60",newMine.path("confirmedRefundAmountYuan").asText());
                    assertEquals("0.90",newMine.path("netConfirmedAmountYuan").asText());
                    var originalStore=stored(jdbc,managerReg);assertEquals("0.90",originalStore.at("/metrics/netConfirmedCommissionYuan").asText());
                    var personalNet=stored(jdbc,person);assertEquals("0.90",personalNet.at("/otherStoreMetrics/netConfirmedCommissionYuan").asText());
                    assertEquals("0.00",personalNet.at("/currentStoreMetrics/confirmedRefundYuan").asText());
                    assertEquals(refundPeriod,stored(jdbc,cn));assertEquals(other,stored(jdbc,outsider));
                    assertEquals(beforeRefund,ok(http,signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",
                           BASE+"/months/"+SIGN+"/versions/"+beforeRefundVersion+"?scope=COMPANY","")));
                    assertEquals(refunded,ok(listing.refundHttp,signed(auth,authFixture,gateway,BUYER,LISTING,"POST",refundRoot+"/actual/v1",actualBody)));
                    dispatcher.dispatch();assertEquals(outboxBeforeRefund+1,listing.outboxCount());
                    assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,wire.deliver(recoveredConsumer,refundEvent));drained(jdbc);
                    assertEquals(net,stored(jdbc,on));
                    System.out.println("SALES35_REFUND_REAL_HTTP_SIGNED_NATIVE_PROJECTION_OUTBOX_ORIGINAL_MONTH_HISTORY_OK");
                    var stale=signed(auth,authFixture,gateway,ADMIN,PLATFORM,"GET",oldNov,"");authFixture.revoke(ADMIN,ALL);
                    assertTrue(http.perform(stale).andReturn().getResponse().getStatus()>=400);
                    long now=Instant.now().getEpochSecond();
                    assertThrows(RuntimeException.class,()->lr.proxy.refreshRegistered(UUID.randomUUID().toString(),projectionProof(platform,on.ref(),now,now+5)));
                    assertThrows(RuntimeException.class,()->lr.proxy.refreshRegistered(on.ref(),projectionProof(platform,on.ref(),now-12,now-7)));
                    System.out.println("SALES32_EVENT_NATIVE_AUTH_LISTING_PLATFORM_ORIGINAL_MONTH_RECOVERY_SCOPE_OK");
                }finally{recoveredExecutor.shutdown();recoveredExecutor.awaitTermination(5,TimeUnit.SECONDS);}
            }finally{executor.shutdown();executor.awaitTermination(5,TimeUnit.SECONDS);}
        }finally{org.apache.dubbo.rpc.model.ApplicationModel.defaultModel().destroy();}
    }
}
