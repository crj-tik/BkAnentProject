package com.bkanent.listing.customer;

import com.bkanent.common.authz.HandoffIsolatedAdminSupport;
import com.bkanent.common.authz.HrHandoffIngress;
import java.util.UUID;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.service.EchoService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/** 明确隔离验收才预热真实原引用的传输，不调用业务、不改变原1000ms业务超时。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,"handoff.hr-rehearsal.listing-customer-transport-probe"},havingValue="true")
class ListingCustomerVerifyTransportProbe{
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ListingCustomerVerifyTransportProbe.class);
    @Bean
    ApplicationListener<ApplicationReadyEvent> listingCustomerTransportReady(CustomerProfileVerifyClient actual,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return ignored->actual.requireIsolatedTransportReady();
    }
    static void requireEcho(Object sameProxy){
        if(!(sameProxy instanceof EchoService echo))throw new IllegalStateException("隔离原房源档案RPC缺真实回声能力");
        long started=System.nanoTime();
        for(int attempt=1;attempt<=4;attempt++){
            if(Thread.currentThread().isInterrupted()||(System.nanoTime()-started)/1_000_000>=7000)break;
            String challenge="hr-isolated-listing-owner-transport:"+UUID.randomUUID();
            long before=System.nanoTime();
            Object result;
            try{result=echo.$echo(challenge);}
            catch(RuntimeException failed){
                if(!isTimeout(failed))throw new IllegalStateException("隔离原房源档案RPC回声失败");
                pause();continue;
            }
            if(!challenge.equals(result))throw new IllegalStateException("隔离原房源档案RPC回声不一致");
            long elapsed=(System.nanoTime()-before)/1_000_000;
            if(elapsed<1000&&(System.nanoTime()-started)/1_000_000<8000){
                LOG.info("HR_ISOLATED_LISTING_CUSTOMER_TRANSPORT_READY elapsed_ms={}",elapsed);return;
            }
            pause();
        }
        throw new IllegalStateException("隔离原房源档案RPC回声未及时就绪");
    }
    private static boolean isTimeout(RuntimeException failure){
        Throwable cause=failure;
        for(int i=0;i<8&&cause!=null;i++,cause=cause.getCause()){
            if(cause instanceof RpcException rpc&&rpc.getCode()!=RpcException.UNKNOWN_EXCEPTION)return rpc.isTimeout();
            if(cause instanceof org.apache.dubbo.remoting.TimeoutException||cause instanceof java.util.concurrent.TimeoutException)return true;
        }
        return false;
    }
    private static void pause(){
        try{Thread.sleep(250);}
        catch(InterruptedException cancelled){Thread.currentThread().interrupt();throw new IllegalStateException("隔离原房源档案RPC回声已取消");}
    }
}
