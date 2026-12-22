package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin;
import java.nio.file.*;
import java.time.*;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

public record ListingHrCollaborationOriginFixture(JdbcTemplate jdbc) {
    public static ListingHrCollaborationOriginFixture attach(JdbcTemplate jdbc,ListingSigningCollaborationService service) throws Exception {
        Path ddl=Path.of("../scripts/verification/fixtures/listing-hr-collaboration-side.sql");
        jdbc.execute(Files.readString(ddl).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB",""));
        service.bindHrCollaborationOrigin(new ListingHrCollaborationOrigin(jdbc,101,Clock.systemUTC()));
        return new ListingHrCollaborationOriginFixture(jdbc);
    }
    public record Switch(java.util.concurrent.atomic.AtomicBoolean complete,java.util.concurrent.atomic.AtomicReference<Instant> clock,long deadline) { }
    public Switch prepareBuyer(ListingSigningCollaborationService service,String collaboration,ListingSigningCurrentVersionService versions,
                               ListingSigningCollaborationCorrectionService corrections) throws Exception {
        for(var name:java.util.List.of("listing-hr-collaboration-buyer-handler.sql","listing-hr-effect-membership.sql")){
            var ddl=Files.readString(Path.of("../scripts/verification/fixtures",name))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","");
            for(var sql:ddl.split(";\\s*\\n"))if(!sql.isBlank())jdbc.execute(sql);
        }
        var j=java.security.KeyPairGenerator.getInstance("Ed25519");var m=j.generateKeyPair();var l=j.generateKeyPair();
        var mp=new Pin("hr-market",m.getPublic());var lp=new Pin("hr-list",l.getPublic());
        var completes=new java.util.concurrent.atomic.AtomicBoolean(false);
        var clockRef=new java.util.concurrent.atomic.AtomicReference<Instant>(Instant.now());
        var time=new Clock(){
            @Override public Instant instant(){return clockRef.get();}
            @Override public ZoneId getZone(){return ZoneOffset.UTC;}
            @Override public Clock withZone(ZoneId z){return Clock.fixed(instant(),z);}
        };
        var receipt=new java.util.concurrent.atomic.AtomicReference<String>();
        HrHandoffEffectiveVisibilityRpc q=signed->{
            signed.verify(lp,time.instant());
            if(!completes.get()||!receipt.get().equals(signed.receipt()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(signed,time.instant(),mp.id(),m.getPrivate());
        };
        var origin=new ListingHrCollaborationOrigin(jdbc,101,time);
        var scope=new ListingHrCollaborationBuyer(jdbc,origin,q,mp,lp.id(),l.getPrivate(),time);
        service.bindHrCollaborationBuyer(scope);
        versions.bindHrCollaborationBuyer(scope);
        corrections.bindHrCollaborationBuyer(scope);
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,456,457,"a".repeat(64)),882,1,"b".repeat(64));
        var key=UUID.fromString(collaboration);var source=origin.source(t,11,key);
        org.junit.jupiter.api.Assertions.assertNotNull(source);
        var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        var work=new ListingHrEffectMembership(jdbc);
        var p=tx.execute(st->{
            String item=scope.persistVerified(t,11,key,source,43,null,false);
            work.recordPrepared(t,"c".repeat(64),"d".repeat(64),java.util.List.of(new ListingHrEffectMembership.Member(
                    ListingHrEffectMembership.Kind.COLLABORATION_BUYER,11,key,item)));
            return item;
        });
        tx.executeWithoutResult(st->{
            var effect=scope.persistVerified(t,11,key,source,43,p,true);
            receipt.set(work.record(t,"c".repeat(64),java.util.List.of(new ListingHrEffectMembership.Member(
                   ListingHrEffectMembership.Kind.COLLABORATION_BUYER,11,key,effect))));
        });
        return new Switch(completes,clockRef,scope.raw(11,key).deadline());
    }
    public String observe(String id,long outgoing,long originalShop){ return find(id,outgoing,originalShop,Clock.systemUTC()); }
    public String expired(String id,long outgoing,long originalShop){
        var ms=jdbc.queryForObject("SELECT expires_ms FROM listing_signing_collaboration WHERE collaboration_id=?",Long.class,id);
        return find(id,outgoing,originalShop,Clock.fixed(Instant.ofEpochMilli(ms),ZoneOffset.UTC));
    }
    private String find(String id,long outgoing,long originalShop,Clock time){
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.fromString("40000000-0000-4000-8000-000000000000"),
                     101,outgoing,901,"1".repeat(64)),originalShop,1,"2".repeat(64));
        return new ListingHrCollaborationOrigin(jdbc,101,time).source(t,11,UUID.fromString(id));
    }
}
