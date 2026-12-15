package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 同交接案只证明精确的本人咨询切片；无接口、无档案、无跨库全量与正式办结。 */
final class CustomerHandoffInquiryCase {
    private final JdbcTemplate jdbc;
    private final CustomerInquiryHandoffFacts facts;
    private final TransactionTemplate transaction;

    CustomerHandoffInquiryCase(JdbcTemplate jdbc) {
        this.jdbc=Objects.requireNonNull(jdbc);
        this.facts=new CustomerInquiryHandoffFacts(jdbc);
        this.transaction=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        transaction.setReadOnly(true);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(4);
    }

    HandoffFinalizeCaseEvidence.CustomerInquiryProof inspectDeparted(
            HandoffFinalizeCaseEvidence.DepartmentProof department, HandoffFinalizeCaseEvidence.ReadPermit permit,
            String marketingId, PublicKey marketing, String authId, PublicKey auth,
            String customerId, PrivateKey customer, Gate gate, Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || gate==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        final String digest;
        try {
            digest=transaction.execute(status -> {
                // 与真实写账分开；即使调用方当前有写会话，仍要求这条连接在数据库侧只读。
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) return null;
                var store=permit.store();
                // 已离岗不能借原身份；从原本域真实冻结记录定位唯一经纪号。无定位证据不签空。
                var brokers=jdbc.query("""
                        SELECT o.broker_id FROM customer_inquiry_day_store_origin o
                        JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.owner_user_id=o.actor_user_id
                            AND i.broker_id=o.broker_id AND i.listing_id=o.listing_id
                        JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.actor_user_id=i.owner_user_id
                            AND r.operation='customer.inquiry.create' AND r.status='COMPLETED'
                            AND BINARY r.request_id=BINARY o.command_id AND LOWER(HEX(r.request_hash))=o.command_digest
                        WHERE o.actor_user_id=? AND o.company_id=? AND o.attributed_store_org_id=?
                            AND o.attributed_store_business_id=? AND o.attributed_mapping_version=?
                            AND o.attributed_membership_id=?
                        ORDER BY o.inquiry_id LIMIT 65
                        """,(r,n)->new Anchor(r.getLong(1)),scope.outgoing(),scope.company(),store.organization(),
                        store.business(),store.mappingRevision(),store.originMembership());
                if (brokers.isEmpty() || brokers.size()>64 || brokers.get(0).broker()<=0 || brokers.stream().distinct().count()!=1) return null;
                var snapshot=facts.inspect(new CustomerInquiryHandoffFacts.StoreScope(scope.company(),store.organization(),
                        store.business(),scope.outgoing(),brokers.get(0).broker()));
                if (snapshot.blocked() || snapshot.items().isEmpty()) return null;
                var rows=new ArrayList<String>();
                for (var item:snapshot.items()) {
                    // 同数字被重新绑定时，不能将另一映射版里的工作混入当前案。
                    if (item.mappingRevision()!=store.mappingRevision() || item.originDigest()==null) return null;
                    rows.add(item.inquiryId()+":"+item.listingId()+":"+item.lastVerifiedListingVersion()+":"+item.phase()
                            +":"+item.businessDate()+":"+item.originDigest());
                }
                return archiveDigest(permit.nonce(),rows);
            });
        } catch (DataAccessException | TransactionException e) {
            throw unavailable();
        }
        if (digest==null) throw unavailable();
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueCustomerInquiryProof(permit,digest,customerId,customer);
    }

    static String archiveDigest(UUID authorizedReadNonce,List<String> rows) {
        // 每份短票的随机挑战作为盐，防止用该摘要关联其他归档或猜测单项编号。
        return AuthzCanonicalHash.bodyHash((authorizedReadNonce+"\n"+String.join("\n", rows.stream().sorted().toList()))
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static void live(HandoffFinalizeCaseEvidence.ReadPermit permit,String marketingId,PublicKey marketing,
            String authId,PublicKey auth,Gate gate,Clock clock) {
        var challenge=UUID.randomUUID();
        final Live proofs;
        try { proofs=gate.confirm(challenge); }
        catch (AuthzException denied) { throw denied; }
        catch (RuntimeException invalid) { throw unavailable(); }
        if (proofs==null) throw unavailable();
        var at=clock.instant();
        HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(permit,challenge,proofs.marketing(),at,marketingId,marketing);
        HandoffFinalizeCaseEvidence.verifyCustomerLiveAuth(permit,challenge,proofs.auth(),at,authId,auth);
    }

    @FunctionalInterface
    interface Gate { Live confirm(UUID challenge); }
    record Live(HandoffFinalizeCaseEvidence.LiveCheck marketing,HandoffFinalizeCaseEvidence.LiveCheck auth) { }
    private record Anchor(long broker) { }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
