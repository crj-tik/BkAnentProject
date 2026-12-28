package com.bkanent.common.interview;
import com.bkanent.common.rag.*;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class OwnerTradeInterviewWireTest {
    private <T> T wire(T input,Class<T> type) throws Exception {
        var codec=new Fastjson2ConstructorSerialization();
        var output=new ByteArrayOutputStream();
        var writer=codec.serialize(null,output);writer.writeObject(input);writer.flushBuffer();
        return codec.deserialize(null,new ByteArrayInputStream(output.toByteArray())).readObject(type);
    }
    @Test void managedDubboCodecPreservesExactSourceAndSignatureBothDirections() throws Exception {
        var signing=UUID.randomUUID();var completion=UUID.randomUUID();var attestation=UUID.randomUUID().toString();
        var req=new OwnerTradeInterview.TradeRequest(UUID.randomUUID().toString(),1,signing,completion,OwnerTradeInterview.Purpose.OPEN,"a".repeat(64));
        var source=OwnerTradeInterview.sourceRef(1,signing,completion,2,attestation,3,4,5,"b".repeat(64),null,null);
        var facts=new OwnerTradeInterview.Facts(1,signing,completion,2,attestation,3,4,5,null,null,source,OwnerTradeInterview.Outcome.SUCCESS);
        var owner=new OwnerTradeInterview.OwnerRequest(UUID.randomUUID().toString(),2,attestation,3,4,source,OwnerTradeInterview.Purpose.OPEN,"a".repeat(64));
        var proof=new RagAuthEnvelope(1,"key","interview-service","listing-master-service",RagOperation.READ,req.requestId(),
                facts.proofHash(req.hash()),RagActorMode.USER,"12",1,25,null,"proof");
        assertEquals(req.hash(),wire(req,OwnerTradeInterview.TradeRequest.class).hash());
        assertEquals(owner,wire(owner,OwnerTradeInterview.OwnerRequest.class));
        var reply=new OwnerTradeInterview.TradeReply(facts,proof);
        assertEquals(reply,wire(reply,OwnerTradeInterview.TradeReply.class));
        assertEquals(new OwnerTradeInterview.OwnerReply(true,proof),wire(new OwnerTradeInterview.OwnerReply(true,proof),OwnerTradeInterview.OwnerReply.class));
        assertThrows(IllegalArgumentException.class,()->new OwnerTradeInterview.Facts(1,signing,completion,2,attestation,3,4,5,null,null,source,OwnerTradeInterview.Outcome.FAILURE));
    }
}
