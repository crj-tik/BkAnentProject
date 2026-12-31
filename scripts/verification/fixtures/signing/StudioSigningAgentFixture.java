package com.bkanent.agent.studio;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.common.rpc.*;
import com.bkanent.listing.rag.StudioSigningOriginalChain;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.Path;
import java.util.*;
import static org.mockito.Mockito.*;
/** 为真实 Graph 组合注入原域适配器；仅将 RPC 传输替换为同进程交付，不生成业务结果。 */
public final class StudioSigningAgentFixture implements AutoCloseable{
 public final StudioSigningOriginalChain domain;public final StudioSigningActionAdapter adapter;public final StudioManagedListingAdapter listings;public final StudioCustomerReferenceAdapter buyers;public final com.bkanent.listing.controller.StudioSigningDraftOriginalController original;
 public StudioSigningAgentFixture(Path root,Map<String,String> authority)throws Exception{
  domain=StudioSigningOriginalChain.open(root,authority);original=domain.original;
  var p=new AgentRagConsumerProperties();p.setKeyId("studio");p.setSigningSecret(domain.transportKey);
  adapter=new StudioSigningActionAdapter(p);ReflectionTestUtils.setField(adapter,"listing",domain.writer);
  var port=mock(ListingBusinessSourceRpcService.class);when(port.readStudioManagedListing(any(),any(),any())).thenAnswer(i->domain.reader.read(i.getArgument(0),i.getArgument(1),i.getArgument(2)));
  var beans=new DefaultListableBeanFactory();beans.registerSingleton("listing",port);beans.registerSingleton("customer",domain.buyers.rpc());listings=new StudioManagedListingAdapter(p,beans.getBeanProvider(ListingBusinessSourceRpcService.class));buyers=new StudioCustomerReferenceAdapter("studio",domain.transportKey,beans.getBeanProvider(CustomerStudioReferenceRpcService.class));}
 public static StudioSigningAgentFixture open(Path root,Map<String,String> authority)throws Exception{return new StudioSigningAgentFixture(root,authority);}
 public List<Map<String,Object>> targets(){return List.of(Map.of("type","LISTING","id","11","version",5L),Map.of("type","BUYER","id","800"));}
 public void close(){domain.close();}
}
