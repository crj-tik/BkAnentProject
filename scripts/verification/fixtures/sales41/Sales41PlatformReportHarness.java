package com.bkanent.business.sales;

import com.bkanent.auth.authorization.SalesRateAuthFixture;
import com.bkanent.business.config.AnalyticsAuthorizationProperties;
import com.bkanent.business.sales.security.SalesReportAccessClient;
import com.bkanent.business.security.BusinessAuthorizationIngressFilter;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ListingSalesFactsRpcService;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.service.ListingSalesEventDispatcher;
import com.fasterxml.jackson.databind.*;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.rocketmq.client.consumer.listener.*;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.message.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.security.KeyPair;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import static org.junit.jupiter.api.Assertions.*;

/** 真实经营域、签名原源RPC与持久收件调度；唯一替身为MQ网络发送、ACK和投递。 */
public final class Sales41PlatformReportHarness implements AutoCloseable {
    private static final String BASE="/platform-operations/analytics/sales-reports/v1";
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final AuthAuthorizationRpcService auth;
    private final SalesRateAuthFixture authFixture;
    private final JdbcTemplate jdbc;
    private final MockMvc http;
    private final SalesReportComposedAcceptance.Native<ListingSalesFactsRpcService> listing;
    private final AnnotationConfigApplicationContext scheduler;
    private final ExecutorService kick;
    private final MessageListenerConcurrently consumer;
    private final ListingSalesEventDispatcher dispatcher;
    private final Map<String,MessageExt> captured=new LinkedHashMap<>();
    private final List<String> delivered=new ArrayList<>();
    private boolean loseNextAck;
    private boolean schedulerStarted;
    public Sales41PlatformReportHarness(AuthAuthorizationRpcService auth,SalesRateAuthFixture fixture,ApplicationConfig app,
                ListingSalesFactsRpcService source,KeyPair sourceKeys,String sourceKeyId,
                Function<Function<Message,SendResult>,ListingSalesEventDispatcher> transport)throws Exception {
        this(auth,fixture,app,source,sourceKeys,sourceKeyId,transport,null,false,true);
    }

    /** 冷重启：仅使用本次测试的同一文件库，重启时禁止创建或重种原数据。 */
    public Sales41PlatformReportHarness(AuthAuthorizationRpcService auth,SalesRateAuthFixture fixture,ApplicationConfig app,
                ListingSalesFactsRpcService source,KeyPair sourceKeys,String sourceKeyId,
                Function<Function<Message,SendResult>,ListingSalesEventDispatcher> transport,
                java.nio.file.Path persistentDb,boolean reopen,boolean startWorker)throws Exception {
        this.auth=auth;this.authFixture=fixture;
        String url=persistentDb==null?"jdbc:h2:mem:sales41-report-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1":
            "jdbc:h2:file:"+persistentDb.toAbsolutePath()+";MODE=MySQL;DB_CLOSE_DELAY=-1"+(reopen?";IFEXISTS=TRUE":"");
        var ds=new DriverManagerDataSource(url,"sa","");
        jdbc=new JdbcTemplate(ds);
        if(!reopen)SalesReportComposedAcceptance.installPlatformReportSchema(jdbc);
        var repository=new SalesReportRepository(jdbc,json,new DataSourceTransactionManager(ds));
        listing=new SalesReportComposedAcceptance.Native<>(app,ListingSalesFactsRpcService.class,source,"sales-facts");
        var access=new SalesReportAccessClient(auth::checkSalesReportScope,listing.proxy::read,listing.proxy::refreshRegistered,
            SalesRateAuthFixture.REPORT_CALLER,fixture.reportKey.getPrivate(),Map.of(SalesRateAuthFixture.KEY_ID,fixture.authority.getPublic()),
            Map.of(sourceKeyId,sourceKeys.getPublic()),Clock.systemUTC());
        var props=new AnalyticsAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(SalesRateAuthFixture.KEY_ID,ServiceIdentityCrypto.encodePublicKey(fixture.authority.getPublic())));
        http=MockMvcBuilders.standaloneSetup(new SalesReportController(new SalesReportService(access,repository)))
            .setControllerAdvice(new SalesReportExceptionHandler(),new AuthzRestExceptionHandler()).addFilters(new BusinessAuthorizationIngressFilter(props)).build();
        scheduler=new AnnotationConfigApplicationContext();
        scheduler.getEnvironment().getPropertySources().addFirst(new MapPropertySource("sales41-isolated-event-queue",
                    Map.of("platform-operations.sales.enabled","true","platform-operations.sales.queue-delay-ms","100")));
        scheduler.register(SalesReportSchedulingConfiguration.class);
        var worker=new SalesReportRefreshWorker(access,repository);
        scheduler.registerBean(SalesReportRefreshWorker.class,()->worker);
        if(startWorker)startScheduler();
        var mq=new SalesReportEventConsumerConfiguration();kick=mq.salesBusinessEventKick();
        consumer=(MessageListenerConcurrently)mq.salesBusinessEventListener(repository,json,worker,kick,
            "127.0.0.1:1","sales41-controlled-no-broker",sourceKeyId,ServiceIdentityCrypto.encodePublicKey(sourceKeys.getPublic())).getMessageListener();
        dispatcher=transport.apply(message->{
            try{
                assertEquals(SalesBusinessEvent.TOPIC,message.getTopic());assertEquals("LISTING",message.getTags());
                var event=json.readValue(message.getBody(),SalesBusinessEvent.Event.class);
                assertEquals(event.eventId(),message.getKeys());
                SalesBusinessEvent.verify(event,Map.of(sourceKeyId,sourceKeys.getPublic()));
                var copy=new MessageExt();copy.setTopic(message.getTopic());copy.setTags(message.getTags());copy.setKeys(message.getKeys());
                copy.setBody(message.getBody().clone());copy.setMsgId(UUID.randomUUID().toString());
                MessageExt prior=captured.putIfAbsent(event.eventId(),copy);
                if(prior!=null)assertArrayEquals(prior.getBody(),copy.getBody());
                var ack=loseNextAck?SendStatus.FLUSH_DISK_TIMEOUT:SendStatus.SEND_OK;
                loseNextAck=false;
                return new SendResult(ack,copy.getMsgId(),copy.getMsgId(),new MessageQueue(message.getTopic(),"isolated-controlled-no-broker",0),0);
            }catch(Exception failure){throw new IllegalStateException(failure);}
        });
    }
    private static String monthPath(String month,String scope){return BASE+"/months/"+month+"?scope="+scope;}
    private static String historicPath(String month,String scope,long version){return BASE+"/months/"+month+"/versions/"+version+"?scope="+scope;}
    private JsonNode read(long actor,String path)throws Exception{
        var response=http.perform(authFixture.reportSigned(auth,actor,"GET",path,"")).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());
        var root=json.readTree(response.getContentAsString());assertTrue(root.path("success").asBoolean(),root.toString());return root.path("data");
    }
    public JsonNode current(long actor,String month,String scope)throws Exception{return read(actor,monthPath(month,scope));}
    public JsonNode historic(long actor,String month,String scope,long version)throws Exception{return read(actor,historicPath(month,scope,version));}
    public void deny(long actor,String month,String scope,Long version)throws Exception{
        String path=version==null?monthPath(month,scope):historicPath(month,scope,version);
        assertEquals(403,http.perform(authFixture.reportSigned(auth,actor,"GET",path,"")).andReturn().getResponse().getStatus());
    }
    /** 从已持久版本只读观察，不能用GET刷新冒称事件已驱动。 */
    public JsonNode stored(long company,String month,String scope,long ref)throws Exception{
        var rows=jdbc.queryForList("""
            SELECT v.report_json FROM business_sales_report_head h JOIN business_sales_report_version v
            ON h.scope_key=v.scope_key AND h.latest_version=v.version_no
            WHERE h.company_id=? AND h.business_month=? AND h.scope_kind=? AND h.scope_ref=?
            """,String.class,company,month,scope,ref);
        assertEquals(1,rows.size());return json.readTree(rows.get(0));
    }
    public long reportCount(){return count("SELECT COUNT(*) FROM business_sales_report_head");}
    private long count(String statement){return jdbc.queryForObject(statement,Long.class);}
    public SalesBusinessEvent.Event deliverOne(SalesBusinessEvent.Kind kind)throws Exception{
        dispatcher.dispatch();
        var newIds=captured.keySet().stream().filter(id->!delivered.contains(id)).toList();
        assertEquals(1,newIds.size(),"本次实际业务动作应仅生成一项新事件: "+kind);
        var id=newIds.get(0);var message=captured.get(id);
        var event=json.readValue(message.getBody(),SalesBusinessEvent.Event.class);assertEquals(kind,event.kind());
        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,consumer.consumeMessage(List.of(message),null));
        delivered.add(id);drained();return event;
    }
    public void noNewMessage(){dispatcher.dispatch();assertEquals(delivered.size(),captured.size());}

    public void deliverAllPending()throws Exception{
        dispatcher.dispatch();
        for(var current:captured.entrySet()){
            if(delivered.contains(current.getKey()))continue;
            assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,consumer.consumeMessage(List.of(current.getValue()),null));
            delivered.add(current.getKey());
        }
        drained();
    }
    public long versionCount(){return count("SELECT COUNT(*) FROM business_sales_report_version");}
    public long inboxCount(){return count("SELECT COUNT(*) FROM business_sales_report_event_inbox");}
    public String inboxState(String eventId){
        return jdbc.queryForObject("SELECT state FROM business_sales_report_event_inbox WHERE event_id=?",String.class,eventId);
    }
    // 关调度器不伪造队列表，模拟Broker已投递但生产者未收到ACK，收件方实际持久化后尚未回算。
    public byte[] suspendAndReceiveWithoutProducerAck(SalesBusinessEvent.Kind kind)throws Exception{
        if(schedulerStarted)scheduler.close();
        kick.shutdown();assertTrue(kick.awaitTermination(5,TimeUnit.SECONDS));
        loseNextAck=true;dispatcher.dispatch();
        var pending=captured.keySet().stream().filter(id->!delivered.contains(id)).toList();
        assertEquals(1,pending.size());
        String id=pending.get(0);var message=captured.get(id);
        var event=json.readValue(message.getBody(),SalesBusinessEvent.Event.class);assertEquals(kind,event.kind());
        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,consumer.consumeMessage(List.of(message),null));
        assertEquals("PENDING",inboxState(id));delivered.add(id);return message.getBody().clone();
    }
    public void startScheduler(){scheduler.refresh();schedulerStarted=true;}
    public void recoverPending()throws Exception{startScheduler();drained();}
    public void resendRecovered(String id,byte[] originalBody)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(!captured.containsKey(id)){
            dispatcher.dispatch();
            if(System.nanoTime()>until)throw new AssertionError("原待重投消息在真实截止时间后未恢复");
            Thread.sleep(100);
        }
        assertEquals(1,captured.size());assertArrayEquals(originalBody,captured.get(id).getBody());
        long events=inboxCount(),versions=versionCount();
        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,consumer.consumeMessage(List.of(captured.get(id)),null));
        delivered.add(id);drained();
        assertEquals(events,inboxCount());assertEquals(versions,versionCount());
    }
    public void replayAll()throws Exception{
        long events=count("SELECT COUNT(*) FROM business_sales_report_event_inbox"),versions=count("SELECT COUNT(*) FROM business_sales_report_version");
        for(String id:delivered)assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,consumer.consumeMessage(List.of(captured.get(id)),null));
        drained();assertEquals(events,count("SELECT COUNT(*) FROM business_sales_report_event_inbox"));
        assertEquals(versions,count("SELECT COUNT(*) FROM business_sales_report_version"));
    }
    private void drained()throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while(count("SELECT COUNT(*) FROM business_sales_report_event_inbox WHERE state='PENDING'")!=0
                ||count("SELECT COUNT(*) FROM business_sales_report_event_task WHERE requested_generation>processed_generation")!=0){
            if(System.nanoTime()>until)throw new AssertionError("经营事实事件未完成原月持久回算");
            Thread.sleep(40);
        }
    }
    @Override public void close()throws Exception{
        if(schedulerStarted)scheduler.close();kick.shutdown();assertTrue(kick.awaitTermination(5,TimeUnit.SECONDS));listing.close();
    }
}
