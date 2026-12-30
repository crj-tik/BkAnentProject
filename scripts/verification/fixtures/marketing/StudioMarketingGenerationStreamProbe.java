package com.bkanent.agent.stream;

import com.bkanent.agent.studio.StudioMarketingGenerationReadGuard;
import com.bkanent.common.agent.SessionStreamEvent;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.*;

/** 原 SSE 发送/回放实际 emitter 路径的受控 event transport，不造新订阅系统。 */
public final class StudioMarketingGenerationStreamProbe {
    private final InMemorySessionStreamService stream;private final Recording emitter;
    private final String session,run;
    private static final class Recording extends SseEmitter {
        final AtomicInteger count=new AtomicInteger();
        @Override public void send(SseEventBuilder builder){count.incrementAndGet();}
    }
    private StudioMarketingGenerationStreamProbe(StudioMarketingGenerationReadGuard guard,String session,String run,boolean replay){
        this.session=session;this.run=run;emitter=new Recording();
        var bus=new InMemorySessionEventBus();var audit=mock(SessionEventAuditService.class);
        when(audit.recordAndEnrich(any())).thenAnswer(i->i.getArgument(0));
        if(replay){
            when(audit.replay(eq(session),eq(run),isNull(),anyLong(),anyInt())).thenAnswer(i->i.<Long>getArgument(3)==0L?List.of(event(1)):List.of());
        }
        stream=new InMemorySessionStreamService(new LocalSessionEventBus(bus),bus,audit){@Override SseEmitter createEmitter(){return emitter;}};
        ReflectionTestUtils.setField(stream,"marketingGenerationGuard",guard);
        stream.subscribe(session,run,null,null);
    }
    private SessionStreamEvent event(long sequence){
        return new SessionStreamEvent(session,run,"marketing-agent","agent.delta","合成原正文",Map.of(),"trace",sequence,
            "stream-test-"+sequence,sequence,null,null,null,"agent_execution",false,"user");
    }
    public static StudioMarketingGenerationStreamProbe open(StudioMarketingGenerationReadGuard guard,String session,String run,boolean replay){
        return new StudioMarketingGenerationStreamProbe(guard,session,run,replay);
    }
    public void send(long sequence){stream.publish(event(sequence));}
    public int sent(){return emitter.count.get();}
    public void close(){emitter.complete();}
}
