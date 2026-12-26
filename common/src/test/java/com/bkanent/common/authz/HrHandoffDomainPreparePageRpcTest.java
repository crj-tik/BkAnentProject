package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static com.bkanent.common.authz.HrHandoffDomainPreparePageRpc.*;
import static org.junit.jupiter.api.Assertions.*;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class HrHandoffDomainPreparePageRpcTest {
    @Test void observationAndOriginalPreparationReceiptHaveDistinctExactBoundPurpose() throws Exception {
        var kg=KeyPairGenerator.getInstance("Ed25519");var m=kg.generateKeyPair();var a=kg.generateKeyPair();var d=kg.generateKeyPair();
        var market=new Pin("test-market",m.getPublic());var auth=new Pin("test-auth",a.getPublic());var domain=new Pin("test-domain",d.getPublic());
        var now=Instant.ofEpochSecond(100);
        var source=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("original"));
        var seals=new ArrayList<SourceSeal>();
        for(var familyDomain:Domain.values()){
            var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==familyDomain)
                    .map(f->new FamilyCut(f,digest("coverage:"+f),List.of())).toList();
            seals.add(new SourceSeal(familyDomain,caseKey(source,881),UUID.randomUUID(),cuts,100,108,"fixture",null));
        }
        var manifest=HrHandoffAuthorityRpc.manifest(source,881,seals);var target=new Target(source,881,1,digest(manifest));
        var page=HrHandoffBatchPlan.fromFrozenManifest(target,manifest).first(Domain.CUSTOMER);
        var req=HrHandoffBatchPrepareRpc.Request.sign(target,UUID.randomUUID(),digest("command"),digest("approved"),UUID.randomUUID(),
                Domain.CUSTOMER,page,now,market.id(),m.getPrivate());
        var permit=HrHandoffBatchPrepareRpc.Reply.sign(req,UUID.randomUUID(),digest("source"),43,108,now,auth.id(),a.getPrivate());
        var read=Command.sign(HrHandoffDomainPreparePageRpc.Action.OBSERVE,req,permit,now,market.id(),m.getPrivate());
        var write=Command.sign(HrHandoffDomainPreparePageRpc.Action.PREPARE,req,permit,now,market.id(),m.getPrivate());
        read.verify(HrHandoffDomainPreparePageRpc.Action.OBSERVE,Domain.CUSTOMER,market,auth,now);
        write.verify(HrHandoffDomainPreparePageRpc.Action.PREPARE,Domain.CUSTOMER,market,auth,now);
        assertThrows(AuthzException.class,()->read.verify(HrHandoffDomainPreparePageRpc.Action.PREPARE,Domain.CUSTOMER,market,auth,now));
        var absent=View.sign(read,State.NOT_ACCEPTED,null,null,0,false,now,domain.id(),d.getPrivate());
        absent.verify(read,domain,now);
        assertThrows(AuthzException.class,()->absent.verify(write,domain,now));
        assertThrows(AuthzException.class,()->View.sign(write,State.NOT_ACCEPTED,null,null,0,false,now,domain.id(),d.getPrivate()));
        var ready=View.sign(write,State.PREPARED_NO_EFFECT,digest("scope"),digest("receipt"),0,false,now,domain.id(),d.getPrivate());
        ready.verify(write,domain,now);
        assertThrows(AuthzException.class,()->ready.verify(read,domain,now));
        assertThrows(AuthzException.class,()->ready.verify(write,market,now));
        assertThrows(AuthzException.class,()->ready.verify(write,domain,now.plusSeconds(8)));
    }
}
