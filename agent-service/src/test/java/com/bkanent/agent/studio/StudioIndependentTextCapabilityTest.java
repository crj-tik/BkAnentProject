package com.bkanent.agent.studio;
import com.bkanent.agent.registry.*;
import com.bkanent.common.agent.AgentCard;
import com.bkanent.common.rpc.StudioIndependentTextRpcService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class StudioIndependentTextCapabilityTest{
    @Test void showsOnlyIndependentExistingRoleOperationsOnV3(){
        var reg=mock(AgentRegistry.class);
        var card=new AgentCard("marketing-agent","营销","测试","1",List.of(),List.of("marketing"),true,true,"http://localhost/a2a",List.of("text"),List.of("text"));
        when(reg.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("marketing-agent","http://localhost","/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var s=new StudioCapabilityService(reg);String w=StudioIndependentTextRpcService.WRITE,p=StudioIndependentTextRpcService.PUBLISH;
        assertThat(ops(s,41L,42L,w,p)).isEqualTo(List.of());s.setStudioIndependentTextEnabled(true);
        assertThat(ops(s,null,42L,w,p)).isEqualTo(List.of());assertThat(ops(s,41L,42L,"marketing.draft.review.own")).isEqualTo(List.of());
        assertThat(ops(s,41L,null,w,p)).isEqualTo(List.of("INDEPENDENT_TEXT_SAVE_SUBMIT"));
        assertThat(ops(s,41L,42L,p)).isEqualTo(List.of("INDEPENDENT_TEXT_DEPARTMENT_APPLY"));
        assertThat(ops(s,41L,42L,w,p)).isEqualTo(List.of("INDEPENDENT_TEXT_SAVE_SUBMIT","INDEPENDENT_TEXT_DEPARTMENT_APPLY"));
        when(reg.listDescriptors()).thenReturn(List.of());assertThat(ops(s,41L,42L,w,p)).isEqualTo(List.of());
    }
    private Object ops(StudioCapabilityService s,Long company,Long department,String... permissions){
        return s.list(true,null,null,null,company,department,List.of(permissions)).stream().filter(m->"marketing".equals(m.get("id"))).findFirst().orElseThrow().get("directOperations");
    }
    @Test void staleHistoryOrNegatedRequestOrNonIntegralVersionNeverAuthorize(){
        var a=new StudioIndependentTextActionAdapter(new StaticListableBeanFactory().getBeanProvider(StudioIndependentTextRpcService.class),"unit",UUID.randomUUID().toString());
        var id=UUID.randomUUID()+":"+"a".repeat(64);Map<String,Object> ref=Map.of("type","MARKETING_INDEPENDENT_TEXT","id",id,"version",1);
        String goal="MARKETING_INDEPENDENT_TEXT_SUBMIT",yes="请将这份独立原文送审";
        assertThat(a.prepare("1",goal,yes,List.of(),List.of(ref))).isNull();
        assertThat(a.prepare("1",goal,"不要将这份独立原文送审",List.of(ref),List.of())).isNull();
        assertThat(a.prepare("1",goal,yes,List.of(ref,ref),List.of())).isNull();
        assertThat(a.prepare("1",goal,yes,List.of(Map.of("type","MARKETING_INDEPENDENT_TEXT","id",id,"version",1.8d)),List.of())).isNull();
        assertThat(a.prepare("1","MARKETING_DEPARTMENT_APPLICATION",yes,List.of(ref),List.of())).isNull();
        assertThatThrownBy(()->a.prepare("1",goal,yes,List.of(ref),List.of())).isInstanceOf(com.bkanent.common.authz.AuthzException.class);
    }
}
