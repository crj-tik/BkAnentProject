package com.bkanent.listing.service;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

public final class ListingHrReturnedTransferFixture {
    public static AtomicBoolean attach(JdbcTemplate jdbc,ListingTransferEvidenceService evidence,ListingTransferReviewQueueService queue,
            ListingTransferCompletionService reviewers,String signing,String returned) throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519");var mark=gen.generateKeyPair();var listing=gen.generateKeyPair();var clock=Clock.systemUTC();
        var aggregate=new java.util.concurrent.atomic.AtomicReference<String>();
        var live=new AtomicBoolean();var markPin=new Pin("marketing-test",mark.getPublic()); var listPin=new Pin("listing-test",listing.getPublic());
        HrHandoffEffectiveVisibilityRpc central=q->{
            q.verify(listPin,clock.instant());
            if(!live.get() || !java.util.Objects.equals(aggregate.get(),q.receipt())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),markPin.id(),mark.getPrivate());
        };
        var work=new ListingHrReturnedTransfer(jdbc,central,markPin,listPin.id(),listing.getPrivate(),clock);
        evidence.bindHrReturnedTransfer(work);queue.bindHrReturnedTransfer(work);reviewers.bindHrReturnedTransfer(work);
        var target=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,123,124,"1".repeat(64)),882,1,"2".repeat(64));
        var origin=work.origin(target,11,signing,returned); assertNotNull(origin);
        assertNull(work.origin(new Target(target.source(),881,1,target.manifestDigest()),11,signing,returned));
        var tx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        var prepared=tx.execute(status->work.persistVerified(target,origin,42,null,false));
        assertThrows(AuthzException.class,()->tx.execute(status->work.persistVerified(target,origin,42,"0".repeat(64),true)));
        tx.executeWithoutResult(status->{
            var effect=work.persistVerified(target,origin,42,prepared,true);
            var m=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.RETURNED_TRANSFER,11,UUID.fromString(signing),effect);
            aggregate.set(new ListingHrEffectMembership(jdbc).record(target,"a".repeat(64),java.util.List.of(m)));
            assertNotEquals(effect,aggregate.get());
        });
        return live;
    }
}
