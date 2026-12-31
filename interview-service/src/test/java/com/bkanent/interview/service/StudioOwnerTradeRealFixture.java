package com.bkanent.interview.service;
import com.bkanent.common.interview.*;
import com.bkanent.common.rpc.StudioOwnerTradeRpcService;
import com.bkanent.interview.runtime.OwnerTradeInterviewController;
import com.bkanent.interview.config.*;
import java.security.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.jdbc.support.JdbcTransactionManager;
/** 仅隔离：真实 Interview、Listing、Customer 的 H2 原业务方法和原 HTTP 控制器，绝不联系受访者。 */
public final class StudioOwnerTradeRealFixture implements AutoCloseable{
    final OwnerTradeInterviewHttpTest f;
    final StudioOwnerTradeProvider provider;
    final AutoCloseable cust,list;
    final StudioOwnerTrade.Target target;
    StudioOwnerTradeRealFixture(OwnerTradeInterviewHttpTest f,StudioOwnerTradeProvider p,AutoCloseable cust,AutoCloseable list,StudioOwnerTrade.Target target){
        this.f=f;provider=p;this.cust=cust;this.list=list;this.target=target;
    }
    static StudioOwnerTradeProvider provider(OwnerTradeInterviewHttpTest f,String agentId,KeyPair agent,String interviewId,KeyPair interview){
        var bs=new OwnerTradeInterviewBindingStore(f.jdbc);var orig=new OwnerTradeInterviewService(f.source,bs,f.prep,f.auth,f.sessionMapper,new InterviewRuntimeProperties(),f.authorizationProperties,
            new JdbcTransactionManager(f.jdbc.getDataSource()));
        return new StudioOwnerTradeProvider(orig,f.source,bs,f.auth,Map.of(f.keyId,f.keys.getPublic()),Map.of(agentId,agent.getPublic()),interviewId,interview.getPrivate());
    }
    public static StudioOwnerTradeRealFixture open(String authId,KeyPair issuer,String agentId,KeyPair agent,String interviewId,KeyPair interview)throws Exception{
        var f=new OwnerTradeInterviewHttpTest();f.keys=issuer;f.keyId=authId;f.setup();
        var c=Class.forName("com.bkanent.customer.service.OwnerTradeCustomerRehearsal");var l=Class.forName("com.bkanent.listing.rag.OwnerTradeListingRehearsal");
        var cust=(AutoCloseable)c.getMethod("open",String.class,PublicKey.class,String.class).invoke(null,authId,issuer.getPublic(),new String(f.customerKey,StandardCharsets.UTF_8));
        AutoCloseable list=null;try{
            list=(AutoCloseable)l.getMethod("open",String.class,PublicKey.class,String.class,UUID.class,long.class)
                    .invoke(null,authId,issuer.getPublic(),new String(f.listingKey,StandardCharsets.UTF_8),c.getMethod("attestationId").invoke(cust),c.getMethod("identityRevision").invoke(cust));
            f.signing=(UUID)l.getMethod("signingId").invoke(list);f.completion=(UUID)l.getMethod("completionId").invoke(list);
            ReflectionTestUtils.setField(f.source,"listing",l.getMethod("rpc").invoke(list));ReflectionTestUtils.setField(f.source,"customer",c.getMethod("rpc").invoke(cust));
            var old=f.ok("POST","/interviews/owner-trade/eligibility",Map.of("listingId","11","signingId",f.signing.toString(),"completionId",f.completion.toString()),"123",f.ops);
            return new StudioOwnerTradeRealFixture(f,provider(f,agentId,agent,interviewId,interview),cust,list,
                new StudioOwnerTrade.Target(11,f.signing,f.completion,old.path("sellerProfileId").asLong(),old.path("sourceRef").asText()));
        }catch(Exception|Error e){if(list!=null)list.close();cust.close();throw e;}
    }
    public StudioOwnerTradeRpcService provider(){return provider;}
    public StudioOwnerTrade.Target target(){return target;}
    public OwnerTradeInterviewController originalController(){return f.mvc.getDispatcherServlet().getWebApplicationContext().getBean(OwnerTradeInterviewController.class);}
    public org.springframework.test.web.servlet.MockMvc originalMvc(){return f.mvc;}
    public InterviewAuthorizationProperties originalPolicy(){return f.authorizationProperties;}
    public Map<String,Integer> counts(){return Map.of("sessions",count("interview_session"),"bindings",count("interview_owner_trade_binding"),"invitations",count("interview_owner_invitation"),"respondLeases",count("interview_owner_respond_lease"));}
    private int count(String table){return f.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    public void voidCompletion()throws Exception{list.getClass().getMethod("voidCompletion").invoke(list);}
    public void invalidateOwner()throws Exception{cust.getClass().getMethod("invalidate").invoke(cust);}
    public void close()throws Exception{try{list.close();}finally{cust.close();}}
}
