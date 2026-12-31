package com.bkanent.agent.studio;

import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.listing.rag.StudioBookingOriginalChain;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;
/** 仅替换 Dubbo 进程传输，领域写入和读回都用双库原服务。 */
public final class StudioBookingAgentFixture {
    public static StudioBookingAdapter adapter(StudioBookingOriginalChain d,StudioRepository db,StudioJson json){
        var properties=new AgentRagConsumerProperties();properties.setKeyId(d.keyId());properties.setSigningSecret(d.transportKey());
        var wire=mock(ListingBusinessSourceRpcService.class);
        when(wire.readStudioViewingAppointment(any(),any(),any())).thenAnswer(x->d.reader().read(x.getArgument(0),x.getArgument(1),x.getArgument(2)));
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("listingBusinessSourceRpcServiceBridge",wire);
        var reader=new StudioViewingGoalSource(db,json,properties,beans.getBeanProvider(ListingBusinessSourceRpcService.class));
        var adapter=new StudioBookingAdapter(properties,reader);ReflectionTestUtils.setField(adapter,"peer",d.writer());return adapter;
    }
    private StudioBookingAgentFixture(){}
}
