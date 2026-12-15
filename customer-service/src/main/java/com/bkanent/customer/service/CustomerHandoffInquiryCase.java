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
        var digest=project(department,permit,marketingId,marketing,authId,auth,gate,clock,null);
        return HandoffFinalizeCaseEvidence.issueCustomerInquiryProof(permit,digest,customerId,customer);
    }

    HandoffFinalizeCaseEvidence.CustomerInquiryItemProof inspectSelectedDeparted(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest selection,
            String marketingId,PublicKey marketing,String authId,PublicKey auth,
            String customerId,PrivateKey customer,Gate gate,Clock clock) {
        HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemRequest(permit,selection,marketingId,marketing);
        var digest=project(department,permit,marketingId,marketing,authId,auth,gate,clock,selection.selection());
        HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemRequest(permit,selection,marketingId,marketing);
        var opaque=HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(department,selection.selection().inquiry(),customerId,customer);
        return HandoffFinalizeCaseEvidence.issueCustomerInquiryItemProof(selection,opaque,digest,customerId,customer);
    }

    HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof enumerateDepartedOpen(
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest request,String marketingId,PublicKey marketing,String authId,
            PublicKey auth,String customerId,PrivateKey customer,Gate gate,Clock clock) {
        if (marketing==null || auth==null || marketing.equals(auth) || gate==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryRequest(permit,request,marketingId,marketing);
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        var first=readOpenItems(scope,permit);
        if (first==null) throw unavailable();
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        var latest=readOpenItems(scope,permit);
        if (!first.equals(latest)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        // 关闭的原咨询仍可锁定历史所属，但永不进入开放组；确证零项与无可信锚分开。
        var anonymized=latest.stream().map(item->new com.bkanent.common.authz.ListingDraftItemsEvidence.Item(
                HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(department,item.inquiryId(),customerId,customer),
                itemVersion(scope,permit.store(),item))).sorted(java.util.Comparator.comparing(
                com.bkanent.common.authz.ListingDraftItemsEvidence.Item::opaqueRef)).toList();
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryProof(request,anonymized,customerId,customer);
    }

    private java.util.List<CustomerInquiryHandoffFacts.Item> readOpenItems(HandoffFinalizeCaseEvidence.Case scope,
            HandoffFinalizeCaseEvidence.ReadPermit permit) {
        try {
            return transaction.execute(status->{
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) return null;
                var store=permit.store();
                var broker=findOriginalBroker(scope,store,true);
                if (broker==null) return null;
                var snapshot=facts.inspect(new CustomerInquiryHandoffFacts.StoreScope(scope.company(),store.organization(),
                        store.business(),scope.outgoing(),broker));
                if (snapshot.blocked() || snapshot.items().stream().anyMatch(item->item.mappingRevision()!=store.mappingRevision()
                        || item.originDigest()==null)) return null;
                return snapshot.items();
            });
        } catch (DataAccessException | TransactionException invalid) { throw unavailable(); }
    }

    private static String itemVersion(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.FrozenStore store,
            CustomerInquiryHandoffFacts.Item item) {
        return AuthzCanonicalHash.bodyHash((scope.cutDigest()+"\n"+store.mappingRevision()+"\n"+item.inquiryId()+"\n"
                +item.listingId()+"\n"+item.lastVerifiedListingVersion()+"\n"+item.phase()+"\n"
                +item.businessDate()+"\n"+item.originDigest()).getBytes(StandardCharsets.US_ASCII));
    }

    private String project(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            String marketingId,PublicKey marketing,String authId,PublicKey auth,Gate gate,Clock clock,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection selected) {
        if (marketing==null || auth==null || marketing.equals(auth) || gate==null) throw unavailable();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        var digest=snapshotDigest(scope,permit,selected);
        if (digest==null) throw unavailable();
        live(permit,marketingId,marketing,authId,auth,gate,clock);
        // 单项在域内再读一次当前所有者与确切原版；跨库没有原子锁，变动就拒。
        if (selected!=null && !digest.equals(snapshotDigest(scope,permit,selected))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,authId,auth,clock.instant());
        return digest;
    }

    private String snapshotDigest(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection selected) {
        try {
            return transaction.execute(status -> {
                // 与真实写账分开；即使调用方当前有写会话，仍要求这条连接在数据库侧只读。
                if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) return null;
                var store=permit.store();
                // 已离岗不能借原身份；从原本域真实冻结记录定位唯一经纪号。无定位证据不签空。
                var broker=findOriginalBroker(scope,store,false);
                if (broker==null) return null;
                var snapshot=facts.inspect(new CustomerInquiryHandoffFacts.StoreScope(scope.company(),store.organization(),
                        store.business(),scope.outgoing(),broker));
                if (snapshot.blocked() || snapshot.items().isEmpty()) return null;
                if (selected!=null) {
                    var exact=snapshot.items().stream().filter(item -> item.inquiryId()==selected.inquiry()).toList();
                    if (exact.size()!=1) return null;
                    var item=exact.get(0);
                    if (item.mappingRevision()!=store.mappingRevision() || item.listingId()!=selected.listing()
                            || !item.lastVerifiedListingVersion().equals(selected.listingVersion())
                            || !item.phase().equals(selected.phase()) || !item.businessDate().toString().equals(selected.businessDate())
                            || !item.originDigest().equals(selected.commandDigest())) return null;
                    // 版本摘要与本次短票无关；任一原项或来源版变动都不能继续被证明。
                    return itemVersion(scope,store,item);
                }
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
    }

    private Long findOriginalBroker(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.FrozenStore store,
            boolean requireDate) {
        var brokers=jdbc.query("""
                        SELECT o.broker_id FROM customer_inquiry_day_store_origin o
                        JOIN customer_listing_inquiry i ON i.id=o.inquiry_id AND i.owner_user_id=o.actor_user_id
                            AND i.broker_id=o.broker_id AND i.listing_id=o.listing_id
                        JOIN customer_inquiry_command_receipt r ON r.inquiry_id=i.id AND r.actor_user_id=i.owner_user_id
                            AND r.operation='customer.inquiry.create' AND r.status='COMPLETED'
                            AND BINARY r.request_id=BINARY o.command_id AND LOWER(HEX(r.request_hash))=o.command_digest
                        WHERE o.actor_user_id=? AND o.company_id=? AND o.attributed_store_org_id=?
                            AND o.attributed_store_business_id=? AND o.attributed_mapping_version=?
                            AND o.attributed_membership_id=? AND (?=FALSE OR o.business_date=?)
                        ORDER BY o.inquiry_id LIMIT 65
                        """,(r,n)->new Anchor(r.getLong(1)),scope.outgoing(),scope.company(),store.organization(),
                        store.business(),store.mappingRevision(),store.originMembership(),requireDate,java.sql.Date.valueOf(store.businessDate()));
        if (brokers.isEmpty() || brokers.size()>64 || brokers.get(0).broker()<=0 || brokers.stream().distinct().count()!=1) return null;
        return brokers.get(0).broker();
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
