package com.bkanent.listing.source;

import com.bkanent.common.authz.*;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 同一真实 MySQL 盘点五类合成原账；只读账号无写权限。 */
public final class PackagedOpenMaterialsInventory {
    public static void main(String[] args) throws Exception {
        var ds = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + args[0]
                + "/bk_listing?allowPublicKeyRetrieval=true&useSSL=false", "open_inventory_reader",
                System.getenv("BK_OPEN_INVENTORY_DB_PASSWORD"));
        var observed = new ArrayList<java.sql.Connection>();
        var jdbc = new JdbcTemplate(ds) {
            @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
                require(TransactionSynchronizationManager.isActualTransactionActive(), "没有事务");
                require(TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "非只读");
                require(Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),
                        java.sql.Connection.TRANSACTION_SERIALIZABLE), "非串行化截点");
                var connection = DataSourceUtils.getConnection(ds);
                observed.add(connection);
                try { return super.query(sql, mapper, params); }
                finally { DataSourceUtils.releaseConnection(connection, ds); }
            }
        };
        var source = new ListingHandoffOpenMaterialsInventory(jdbc);
        var stage = args[1];
        if ("BRIDGE".equals(stage)) {
            proveCase(source);
            return;
        }
        try (var signed = signedScope(123, 881, 1881, true)) {
            var result=source.inspectCurrentBrokerWithFormalAppointments();
            if ("BLOCKED".equals(stage)) {
                require(result.blocked() && result.drafts().isEmpty() && result.returnedSignings().isEmpty()
                        && result.returnedTransfers().isEmpty() && result.pendingSignings().isEmpty() && result.formalAppointments().isEmpty(), "错误盘点泄露部分");
            } else {
                require(!result.blocked() && result.drafts().size() == 1 && result.returnedSignings().size() == 1
                        && result.returnedTransfers().size() == 1 && result.pendingSignings().size()==4, "四类没有同时命中");
                require("draft-open".equals(result.drafts().get(0).draftId()), "正式登记重复算草稿");
                require("sign-return".equals(result.returnedSignings().get(0).returnId()), "不是签约退回");
                require("transfer-return".equals(result.returnedTransfers().get(0).returnId()), "不是过户退回");
                require(result.pendingSignings().stream().map(ListingHandoffPendingSigningFacts.Item::signingId).toList()
                        .equals(List.of("pending-di","pending-dr","pending-si","pending-sr")), "首次、重提或独立双方待审缺失");
                require(result.pendingSignings().stream().allMatch(item -> item.registrationRevision()==(item.signingId().endsWith("r")?3:1)),
                        "历史材料参与当前待审");
                require(result.formalAppointmentsChecked() && result.formalAppointments().size()==1
                        && "handoff-appt-next".equals(result.formalAppointments().get(0).appointmentId()),"未来真实预约不应夹带过去或已取消");
                require(observed.size() == 5 && observed.stream().allMatch(c -> c == observed.get(0)), "并非同一数据库截点");
            }
        }
        if (!"BLOCKED".equals(stage)) {
            try (var signed = signedScope(123,881,1881,true,102)) {
                var row=source.inspectCurrentBrokerWithFormalAppointments();
                require(row.pendingSignings().isEmpty() && row.formalAppointments().isEmpty(), "已证别企业个案泄露");
            }
            try (var signed = signedScope(127,881,1881,true)) {
                var row=source.inspectCurrentBrokerWithFormalAppointments();
                require(row.pendingSignings().isEmpty() && row.formalAppointments().isEmpty(), "已证别经办个案泄露");
            }
        }
        try (var signed = signedScope(123, 881, 1882, true)) {
            var outside = source.inspectCurrentBrokerWithFormalAppointments();
            require(outside.blocked() && outside.drafts().isEmpty() && outside.returnedSignings().isEmpty()
                    && outside.returnedTransfers().isEmpty() && outside.pendingSignings().isEmpty(), "门店错配暴露");
        }
        try (var signed = signedScope(123, 881, 1881, false)) {
            try { source.inspectCurrentBroker(); throw new AssertionError("无权限读"); }
            catch (AuthzException denied) { require(denied.code() == AuthzErrorCode.PERMISSION_DENIED, "拒绝原因不符"); }
        }
        try (var signed=signedScope(123,881,1881,true,101,false)) {
            try { source.inspectCurrentBrokerWithFormalAppointments(); throw new AssertionError("Listing 读权不能借作本人预约读取"); }
            catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.PERMISSION_DENIED,"预约专门权限拒绝不符"); }
            require(!source.inspectCurrentBroker().formalAppointmentsChecked(),"不把未请求的预约证据算已查");
        }
        System.out.println("HANDOFF_LISTING_FIVE_KINDS_ONE_READONLY_CUT_" + stage + "_OK");
    }

    private static void proveCase(ListingHandoffOpenMaterialsInventory source) throws Exception {
        var path=java.nio.file.Path.of(System.getenv("BK_HANDOFF_REAL_CASE_BRIDGE"));
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var listing=generator.generateKeyPair();
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        writeCase(path.resolve("listing-case-public"),com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(listing.getPublic()));
        var authority=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(java.nio.file.Files.readString(
                waitCase(path.resolve("marketing-case-public"),240)));
        var department=json.readValue(waitCase(path.resolve("marketing-case-proof.json"),240).toFile(),HandoffFinalizeCaseEvidence.DepartmentProof.class);
        var auth=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(java.nio.file.Files.readString(
                waitCase(path.resolve("case-auth-public"),4)));
        var permit=json.readValue(waitCase(path.resolve("case-read-permit.json"),4).toFile(),HandoffFinalizeCaseEvidence.ReadPermit.class);
        if (AuthzRequestScope.present()) throw new AssertionError("不得借原经办登录");
        var count=new java.util.concurrent.atomic.AtomicInteger();
        ListingHandoffOpenMaterialsInventory.ReadLiveGate gate=challenge-> {
            int sequence=count.incrementAndGet();
            try {
                int driftStep="1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_NATIVE_REVIEW"))?14:12;
                if (sequence==driftStep && "1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_ACK_DRIFT"))) {
                    writeCase(path.resolve("pending-transfer-ack-drift-ready"),"before");
                    waitCase(path.resolve("pending-transfer-ack-drift-mutated"),4);
                }
                writeCase(path.resolve("read-challenge-"+sequence),challenge.toString());
                var mark=json.readValue(waitCase(path.resolve("read-marketing-"+sequence+".json"),4).toFile(),HandoffFinalizeCaseEvidence.LiveCheck.class);
                var checked=json.readValue(waitCase(path.resolve("read-auth-"+sequence+".json"),4).toFile(),HandoffFinalizeCaseEvidence.LiveCheck.class);
                return new ListingHandoffOpenMaterialsInventory.ReadCurrent(mark,checked);
            } catch (Exception refused) {
                throw new IllegalStateException(refused);
            }
        };
        if ("1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE"))) {
            var clock=java.time.Clock.systemUTC();
            try {
                source.proveDepartedAdditionalCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                        "fixture-listing-case",listing.getPrivate(),gate,clock);
                throw new AssertionError("五类票不能借旧追加两类");
            } catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.PERMISSION_DENIED,"须按票据独立用途拒绝"); }
            boolean selected="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_ITEM"));
            boolean draftMode="1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_ITEMS"));
            var negative=(selected || draftMode)?java.util.List.<String>of()
                    :java.util.List.of("formal","pending","returned-signing","returned-transfer","draft","cross-store","drift");
            for (var kind:negative) {
                try {
                    source.proveDepartedFiveCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                            "fixture-listing-case",listing.getPrivate(),challenge->{
                                if ("drift".equals(kind) && count.get()==7) {
                                    try {
                                        writeCase(path.resolve("listing-additional-blocked-drift-begin"),"首份真实快照");
                                        waitCase(path.resolve("listing-additional-restored-drift-begin"),4);
                                    } catch (Exception failed) { throw new IllegalStateException(failed); }
                                }
                                return gate.confirm(challenge);
                            },clock);
                    throw new AssertionError("五类同截点误收 "+kind);
                } catch (AuthzException denied) {
                    require(denied.code()==AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,"须确切缺源或漂移拒，不能掩饰批准");
                }
                writeCase(path.resolve("listing-additional-blocked-"+kind),"已阻断");
                waitCase(path.resolve("listing-additional-restored-"+kind),4);
            }
            var aggregate="1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_ITEMS"));
            var five=aggregate?source.proveDepartedFiveEnumerationCut(department,"fixture-marketing-case",authority,permit,"scope",auth,
                    "fixture-listing-case",listing.getPrivate(),gate,clock)
                    :source.proveDepartedFiveCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                    "fixture-listing-case",listing.getPrivate(),gate,clock);
            require(count.get()==(selected || draftMode?2:10),"各缺证、双活查到漂移、双活正例");
            var day=permit.store().businessDate();
            long planned=Long.parseLong(java.nio.file.Files.readString(waitCase(path.resolve("listing-additional-fixture-planned"),4)).strip());
            var expected=java.util.List.of(
                    ListingHandoffOpenMaterialsInventory.frame("DRAFT","draft-open",91101,5,day,1,"1".repeat(64)),
                    ListingHandoffOpenMaterialsInventory.frame("RETURNED_SIGNING","sign-correct",91102,"sign-return",2,1,5,
                            "1".repeat(64),"2".repeat(64),day),
                    ListingHandoffOpenMaterialsInventory.frame("RETURNED_TRANSFER","transfer-return","transfer-material",91103,
                            "sign-approved",2,1,day,"1".repeat(64),"2".repeat(64)),
                    ListingHandoffOpenMaterialsInventory.frame("PENDING_SIGNING","pending-si",91104,"hold-si",1,5,"1".repeat(64),day),
                    ListingHandoffOpenMaterialsInventory.frame("FUTURE_FORMAL_APPOINTMENT","handoff-appt-next",91101,5,planned,day,"4".repeat(64))
                    ).stream().sorted().toList();
            require(five.sameSnapshotDigest().equals(ListingHandoffOpenMaterialsInventory.caseDigest("LISTING_FIVE_ONE_NATIVE_CUT",
                    department.scope().nonce(),expected)),"五类须各含精确事项，不能把过去或取消预约算进来");
            writeCase(path.resolve("listing-case-proof.json"),json.writeValueAsString(five));
            if ("1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_TRANSFER_BOARD"))) {
                var challenges=json.readValue(waitCase(path.resolve("pending-transfer-board-request.json"),4).toFile(),
                        com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges.class);
                var fresh=json.readValue(waitCase(path.resolve("pending-transfer-fresh-permit.json"),4).toFile(),
                        HandoffFinalizeCaseEvidence.ReadPermit.class);
                require(!permit.nonce().equals(fresh.nonce()) && permit.store().equals(fresh.store()),"不能续认旧短签");
                var both=source.proveDepartedPendingTransferItems(department,"fixture-marketing-case",authority,fresh,
                        challenges,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                require(both.pending().items().size()==1 && both.five().groups().size()==5,"待审核和旧退回必须分开");
                require(count.get()==4,"两类证据共用同一次双活读取");
                String wire=json.writeValueAsString(both);
                require(!wire.contains("material-transfer-review") && !wire.contains("sign-transfer-review"),"不得泄露新业务原号");
                writeCase(path.resolve("pending-transfer-board-proof.json"),wire);
                System.out.println("HANDOFF_LISTING_PENDING_TRANSFER_SIGNED_READ_NATIVE_COLD_OK");
                if ("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_REAL_ACK"))) {
                    for (int i=1;i<=2;i++) {
                        var ackChallenges=json.readValue(waitCase(path.resolve("pending-transfer-ack-request-"+i+".json"),10).toFile(),
                                com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges.class);
                        var ackPermit=json.readValue(waitCase(path.resolve("pending-transfer-ack-permit-"+i+".json"),4).toFile(),
                                HandoffFinalizeCaseEvidence.ReadPermit.class);
                        var paired=source.proveDepartedPendingTransferItems(department,"fixture-marketing-case",authority,ackPermit,
                                ackChallenges,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        require(com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_RECEIPT_SOURCE.equals(paired.pending().kind())
                                && paired.pending().items().equals(both.pending().items()),"收讫专签只查同一现待审项、原版");
                        writeCase(path.resolve("pending-transfer-ack-proof-"+i+".json"),json.writeValueAsString(paired));
                        count.incrementAndGet(); // 独立审核者再把 Auth 当前检查绑定本次接手写挑战。
                    }
                    if ("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_NATIVE_REVIEW"))) {
                        var confirm=json.readValue(waitCase(path.resolve("pending-transfer-read-review-request.json"),10).toFile(),
                                com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges.class);
                        var reviewPermit=json.readValue(waitCase(path.resolve("pending-transfer-read-review-permit.json"),4).toFile(),
                                HandoffFinalizeCaseEvidence.ReadPermit.class);
                        var review=source.proveDepartedPendingTransferItems(department,"fixture-marketing-case",authority,reviewPermit,
                                confirm,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        require(com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_KIND.equals(review.pending().kind())
                                && review.pending().items().equals(both.pending().items()),"独立只读核对现原件版不使用旧收讫证明");
                        writeCase(path.resolve("pending-transfer-read-review-proof.json"),json.writeValueAsString(review));
                        System.out.println("HANDOFF_LISTING_PENDING_TRANSFER_NEW_READONLY_REVIEW_SOURCE_OK");
                    }
                    if ("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_ACK_DRIFT"))) {
                        var changed=json.readValue(waitCase(path.resolve("pending-transfer-ack-request-3.json"),10).toFile(),
                                com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferChallenges.class);
                        var third=json.readValue(waitCase(path.resolve("pending-transfer-ack-permit-3.json"),4).toFile(),
                                HandoffFinalizeCaseEvidence.ReadPermit.class);
                        try {
                            source.proveDepartedPendingTransferItems(department,"fixture-marketing-case",authority,third,changed,
                                    "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                            throw new AssertionError("实际原材料在两次原生读取之间漂移，不能沿用原收讫");
                        } catch (AuthzException denied) {
                            require(denied.code()==AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,"必须按原生漂移拒绝");
                            writeCase(path.resolve("pending-transfer-ack-drift-denied"),denied.code().name());
                        }
                    }
                }
            } else if ("1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_ITEMS"))) {
                for (int run=1;run<=2;run++) {
                    var aggregateSelection=json.readValue(waitCase(path.resolve("all-five-request-"+run+".json"),4).toFile(),
                            com.bkanent.common.authz.ListingDraftItemsEvidence.Request.class);
                    var signedItems=source.proveDepartedFiveItems(department,"fixture-marketing-case",authority,permit,aggregateSelection,
                            "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                    require(signedItems.groups().size()==5 && signedItems.groups().stream().allMatch(group->group.items().size()==1),
                            "确切五类各一项，不能混入取消或过期预约");
                    String wire=json.writeValueAsString(signedItems);
                    require(!wire.contains("handoff-appt-next") && !wire.contains("transfer-material") && !wire.contains("draft-open")
                            && !wire.contains("pending-si") && !wire.contains("sign-correct"),"不能披露业务原号");
                    writeCase(path.resolve("all-five-proof-"+run+".json"),wire);
                }
                require(count.get()==6,"两次整组读取均独立两重真签核验");
                // 组合板专项只跑两次真实整组读；变项/空组专场仍独立跑，不延长5秒短票。
                if (!"1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_UNIFIED_ONLY"))) {
                    writeCase(path.resolve("five-fixture-drift-ready"),"ready");
                    waitCase(path.resolve("five-fixture-drift-mutated"),4);
                    var drifted=json.readValue(waitCase(path.resolve("all-five-drift-request.json"),4).toFile(),
                            com.bkanent.common.authz.ListingDraftItemsEvidence.Request.class);
                    try {
                        source.proveDepartedFiveItems(department,"fixture-marketing-case",authority,permit,drifted,
                                "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        throw new AssertionError("预约真实改期不能复用先前五类截点");
                    } catch (AuthzException denied) {
                        require(denied.code()==AuthzErrorCode.CONTEXT_CONFLICT,"应按真实共同截点漂移拒绝");
                        writeCase(path.resolve("all-five-drift-denied"),denied.code().name());
                    }
                    writeCase(path.resolve("five-fixture-zero-ready"),"ready");
                    waitCase(path.resolve("five-fixture-zero-mutated"),4);
                    var emptyCut=source.proveDepartedFiveEnumerationCut(department,"fixture-marketing-case",authority,permit,"scope",auth,
                            "fixture-listing-case",listing.getPrivate(),gate,clock);
                    writeCase(path.resolve("all-five-empty-cut.json"),json.writeValueAsString(emptyCut));
                    var emptyRequest=json.readValue(waitCase(path.resolve("all-five-empty-request.json"),4).toFile(),
                            com.bkanent.common.authz.ListingDraftItemsEvidence.Request.class);
                    var emptyResult=source.proveDepartedFiveItems(department,"fixture-marketing-case",authority,permit,emptyRequest,
                            "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                    require(emptyResult.groups().get(1).items().isEmpty()
                            && emptyResult.groups().stream().mapToInt(group->group.items().size()).sum()==4,
                            "旧已提交原件可定位门店，但不能将它当成待提交；其余四组独立保持现状");
                    writeCase(path.resolve("all-five-empty-proof.json"),json.writeValueAsString(emptyResult));
                    writeCase(path.resolve("five-fixture-cross-store-ready"),"ready");
                    waitCase(path.resolve("five-fixture-cross-store-mutated"),4);
                    try {
                        source.proveDepartedFiveEnumerationCut(department,"fixture-marketing-case",authority,permit,"scope",auth,
                                "fixture-listing-case",listing.getPrivate(),gate,clock);
                        throw new AssertionError("原店标识冲突不能借已经通过的原案");
                    } catch (AuthzException denied) {
                        require(denied.code()==AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,"原店证据冲突必须阻断，不能误报空");
                        writeCase(path.resolve("all-five-cross-store-denied"),denied.code().name());
                    }
                }
                System.out.println("HANDOFF_LISTING_ENUMERATES_FIVE_ITEMS_IN_ONE_NATIVE_CUT");
                if (!"1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_UNIFIED_ONLY")))
                    System.out.println("HANDOFF_LISTING_EXACT_EMPTY_ANCHORED_AND_CROSS_STORE_BLOCKED");
            } else if ("1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_ITEMS"))) {
                boolean review="1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_REVIEW"));
                boolean returned="1".equals(System.getenv("BK_HANDOFF_LISTING_RETURNED_SIGN_ITEMS"));
                boolean transfer="1".equals(System.getenv("BK_HANDOFF_LISTING_RETURNED_TRANSFER_ITEMS"));
                boolean appointment="1".equals(System.getenv("BK_HANDOFF_LISTING_FORMAL_APPOINTMENT_ITEMS"));
                if (appointment) {
                    long deadline=java.time.Instant.ofEpochSecond(permit.expiresAt()).toEpochMilli();
                    var edge=new ListingHandoffFormalAppointmentFacts.Item("boundary",91101,5,deadline,java.time.LocalDate.parse(day),"4".repeat(64));
                    source.requireAppointmentPermitBeforeOccurrence(permit,java.util.List.of(edge));
                    try {
                        source.requireAppointmentPermitBeforeOccurrence(permit,java.util.List.of(new ListingHandoffFormalAppointmentFacts.Item(
                                edge.appointmentId(),edge.listingId(),edge.listingVersion(),deadline-1,edge.businessDate(),edge.commandDigest())));
                        throw new AssertionError("临界预约不允许持跨时刻短票");
                    } catch (AuthzException rejected) { require(rejected.code()==AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,"边界必须关闭"); }
                }
                if (!review) {
                var wrong=json.readValue(waitCase(path.resolve("draft-items-wrong.json"),4).toFile(),
                        com.bkanent.common.authz.ListingDraftItemsEvidence.Request.class);
                try {
                    if (appointment) source.proveDepartedFormalAppointmentItems(department,"fixture-marketing-case",authority,permit,wrong,
                            "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                    else if (transfer) source.proveDepartedReturnedTransferItems(department,"fixture-marketing-case",authority,permit,wrong,
                            "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                    else if (returned) source.proveDepartedReturnedSigningItems(department,"fixture-marketing-case",authority,permit,wrong,
                            "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                    else source.proveDepartedSigningDraftItems(department,"fixture-marketing-case",authority,permit,wrong,
                            "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                    throw new AssertionError("不能凭错五类截点取得未提交草稿");
                } catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.CONTEXT_CONFLICT,"应按不一致原生截点拒"); }
                }
                var drafts=json.readValue(waitCase(path.resolve("draft-items-request.json"),4).toFile(),
                        com.bkanent.common.authz.ListingDraftItemsEvidence.Request.class);
                if (transfer || appointment) {
                    try {
                        source.proveDepartedReturnedSigningItems(department,"fixture-marketing-case",authority,permit,drafts,
                                "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        throw new AssertionError("过户退回不能借签约退回用途");
                    } catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.PERMISSION_DENIED,"应按独立签名用途拒"); }
                }
                if (returned) {
                    try {
                        source.proveDepartedSigningDraftItems(department,"fixture-marketing-case",authority,permit,drafts,
                                "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        throw new AssertionError("退回专用签名不能借未提交用途");
                    } catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.PERMISSION_DENIED,"应按签名用途拒"); }
                }
                var item=appointment?source.proveDepartedFormalAppointmentItems(department,"fixture-marketing-case",authority,permit,drafts,
                        "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                        :transfer?source.proveDepartedReturnedTransferItems(department,"fixture-marketing-case",authority,permit,drafts,
                        "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                        :returned?source.proveDepartedReturnedSigningItems(department,"fixture-marketing-case",authority,permit,drafts,
                        "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                        :source.proveDepartedSigningDraftItems(department,"fixture-marketing-case",authority,permit,drafts,
                        "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                require(item.items().size()==1 && count.get()==(review?4:5),
                        "从同截点只导当前未提交，已提交和原退回草稿不能包含");
                String expectedRef=appointment ? com.bkanent.common.authz.ListingDraftItemsEvidence.formalAppointmentOpaque(
                        department,"handoff-appt-next","fixture-listing-case",listing.getPrivate())
                        :transfer ? com.bkanent.common.authz.ListingDraftItemsEvidence.returnedTransferOpaque(
                        department,"transfer-return","fixture-listing-case",listing.getPrivate())
                        : returned ? com.bkanent.common.authz.ListingDraftItemsEvidence.returnedOpaque(
                        department,"sign-return","fixture-listing-case",listing.getPrivate())
                        : com.bkanent.common.authz.ListingDraftItemsEvidence.opaque(
                        department,"draft-open","fixture-listing-case",listing.getPrivate());
                require(item.items().get(0).opaqueRef().equals(expectedRef),"只能是原生当前态同版确切项");
                if (transfer) require(item.kind().equals(com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND),
                        "过户退回项不能变成签约退回");
                if (returned) require(item.kind().equals(com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND),
                        "退回项不能变成待审或原草稿");
                var wire=json.writeValueAsString(item);
                require(!wire.contains("draft-open") && !wire.contains("sign-return") && !wire.contains("sign-correct") && !wire.contains("transfer-return") && !wire.contains("transfer-material") && !wire.contains("handoff-appt-next") && !wire.contains("plannedMs") && !wire.contains("listingId") && !wire.contains("profile"),"不可披露原标识与档案");
                writeCase(path.resolve("draft-items-proof.json"),wire);
                System.out.println(appointment?"HANDOFF_LISTING_FORMAL_APPOINTMENT_EXACT_ITEM_FIVE_CUT_NATIVE_OK"
                        :transfer?"HANDOFF_LISTING_TRANSFER_RETURN_EXACT_ITEM_FIVE_CUT_NATIVE_OK"
                        :returned?"HANDOFF_LISTING_CURRENT_RETURN_EXACT_ITEM_FIVE_CUT_NATIVE_OK"
                        :"HANDOFF_LISTING_UNSUBMITTED_2330_EXACT_ITEM_FIVE_CUT_NO_ACTION_OK");
                if ("1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_RECEIPT"))) {
                    for (int i=1;i<=(review?1:2);i++) {
                        var fresh=json.readValue(waitCase(path.resolve("draft-receipt-request-"+i+".json"),4).toFile(),
                                com.bkanent.common.authz.ListingDraftItemsEvidence.Request.class);
                        require(!fresh.nonce().equals(drafts.nonce()),"签收必须重拿新的冻结店原生来源");
                        var during=appointment?source.proveDepartedFormalAppointmentItems(department,"fixture-marketing-case",authority,permit,
                                fresh,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                                :transfer?source.proveDepartedReturnedTransferItems(department,"fixture-marketing-case",authority,permit,
                                fresh,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                                :returned?source.proveDepartedReturnedSigningItems(department,"fixture-marketing-case",authority,permit,
                                fresh,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                                :source.proveDepartedSigningDraftItems(department,"fixture-marketing-case",authority,permit,
                                fresh,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        require(during.items().equals(item.items()),"办理状态/草稿精确版本不得漂移");
                        writeCase(path.resolve("draft-receipt-proof-"+i+".json"),json.writeValueAsString(during));
                        count.incrementAndGet();  // 第三个挑战由接手收讫与独立审核直接请求。
                    }
                    if (review) {
                        var selectedReview=json.readValue(waitCase(path.resolve("draft-review-request.json"),4).toFile(),
                                com.bkanent.common.authz.ListingDraftItemsEvidence.Request.class);
                        var currentReview=appointment?source.proveDepartedFormalAppointmentItems(department,"fixture-marketing-case",authority,
                                permit,selectedReview,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                                :transfer?source.proveDepartedReturnedTransferItems(department,"fixture-marketing-case",authority,
                                permit,selectedReview,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                                :returned?source.proveDepartedReturnedSigningItems(department,"fixture-marketing-case",authority,
                                permit,selectedReview,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock)
                                :source.proveDepartedSigningDraftItems(department,"fixture-marketing-case",authority,
                                permit,selectedReview,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        require(currentReview.items().equals(item.items()) && count.get()==9,"独立复核用新快照和两个真活挑战");
                        writeCase(path.resolve("draft-review-proof.json"),json.writeValueAsString(currentReview));
                    }

                }
            }
            if (selected) {
                boolean receipt="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_RECEIPT"));
                var wrongSelections=receipt?java.util.List.<String>of():java.util.List.of("wrong-revision","returned","other-store");
                for (var suffix:wrongSelections) {
                    var wrong=json.readValue(waitCase(path.resolve("pending-item-"+suffix+".json"),4).toFile(),
                            HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest.class);
                    try {
                        source.proveDepartedPendingSigningItem(department,"fixture-marketing-case",authority,permit,wrong,"scope",auth,
                                "fixture-listing-case",listing.getPrivate(),gate,clock);
                        throw new AssertionError("错误待审来源误签："+suffix);
                    } catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.CONTEXT_CONFLICT,"应原生源拒，非过期或断链"); }
                }
                var exact=json.readValue(waitCase(path.resolve("pending-item-request.json"),4).toFile(),
                        HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest.class);
                var opaque=source.proveDepartedPendingSigningItem(department,"fixture-marketing-case",authority,permit,exact,"scope",auth,
                        "fixture-listing-case",listing.getPrivate(),gate,clock);
                require(opaque.versionDigest().equals(exact.selection().versionDigest()) && count.get()==(receipt?4:7),
                        "仅真实当版；三负例和两轮双活");
                var tree=json.valueToTree(opaque);
                require(tree.size()==5 && !tree.has("signingId") && !tree.has("holdId") && !tree.has("selection"),"不能输出原材料引用");
                writeCase(path.resolve("pending-item-proof.json"),json.writeValueAsString(opaque));
                System.out.println("HANDOFF_LISTING_PENDING_SIGNING_EXACT_ITEM_CURRENT_NATIVE_OK");
                if (receipt) {
                    boolean review="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_REVIEW"));
                    for (int i=1;i<=(review?1:2);i++) {
                        var fresh=json.readValue(waitCase(path.resolve("pending-item-receipt-request-"+i+".json"),4).toFile(),
                                HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest.class);
                        require(!fresh.requestNonce().equals(exact.requestNonce()),"每次收讫需要新原生单项证明");
                        var current=source.proveDepartedPendingSigningItem(department,"fixture-marketing-case",authority,permit,fresh,
                                "scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        require(current.opaqueRef().equals(opaque.opaqueRef()) && current.versionDigest().equals(opaque.versionDigest()),
                                "同项同原申报版在新鲜证据下稳定");
                        writeCase(path.resolve("pending-item-receipt-proof-"+i+".json"),json.writeValueAsString(current));
                        // 两次域内活性之外的第三个挑战由 Marketing 收讫本身发给 Auth。
                        count.incrementAndGet();
                    }
                    if (review) {
                        var selectedForReview=json.readValue(waitCase(path.resolve("pending-item-review-request.json"),4).toFile(),
                                HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest.class);
                        require(!selectedForReview.requestNonce().equals(exact.requestNonce()),"必须新鲜原生单项");
                        var latest=source.proveDepartedPendingSigningItem(department,"fixture-marketing-case",authority,
                                permit,selectedForReview,"scope",auth,"fixture-listing-case",listing.getPrivate(),gate,clock);
                        require(count.get()==9 && latest.opaqueRef().equals(opaque.opaqueRef())
                                && latest.versionDigest().equals(opaque.versionDigest()),"终审原生快照应同一待审项");
                        writeCase(path.resolve("pending-item-review-proof.json"),json.writeValueAsString(latest));
                        System.out.println("HANDOFF_LISTING_PENDING_NATIVE_REVIEW_ITEM_FRESH_OK");
                    } else {
                        require(count.get()==10,"一次原证明和两次独立的收讫前真实原生重读");
                        System.out.println("HANDOFF_LISTING_PENDING_SOURCE_RECHECKED_FOR_TWO_SIGNED_ACKS_OK");
                    }
                }
            }
            System.out.println("HANDOFF_REAL_LISTING_DATABASE_CASE_PROOF_NO_MATERIAL_OK");
            return;
        }
        if ("1".equals(System.getenv("BK_HANDOFF_LISTING_ADDITIONAL"))) {
            var clock=java.time.Clock.systemUTC();
            try {
                source.proveDepartedCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                        "fixture-listing-case",listing.getPrivate(),gate,clock);
                throw new AssertionError("新增票不得借旧三类用途");
            } catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.PERMISSION_DENIED,"须按独立票用途拒绝"); }
            for (var kind:java.util.List.of("formal","pending")) {
                try {
                    source.proveDepartedAdditionalCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                            "fixture-listing-case",listing.getPrivate(),gate,clock);
                    throw new AssertionError("缺本次确切权威来源仍签发了 "+kind);
                } catch (AuthzException denied) { require(denied.code()==AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,"须按原生来源缺失阻断"); }
                writeCase(path.resolve("listing-additional-blocked-"+kind),"已阻断");
                waitCase(path.resolve("listing-additional-restored-"+kind),4);
            }
            var extra=source.proveDepartedAdditionalCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                    "fixture-listing-case",listing.getPrivate(),gate,clock);
            require(count.get()==4,"两个缺源阻断和成功分别应触发真实案卷/授权挑战");
            var day=permit.store().businessDate();
            long planned=Long.parseLong(java.nio.file.Files.readString(
                    waitCase(path.resolve("listing-additional-fixture-planned"),4)).strip());
            require(extra.pendingSigningDigest().equals(ListingHandoffOpenMaterialsInventory.caseDigest("PENDING_SIGNING",
                    department.scope().nonce(),java.util.List.of(ListingHandoffOpenMaterialsInventory.frame(
                            "pending-si",91104,"hold-si",1,5,"1".repeat(64),day)))),"待审核签约精确同版摘要不能缺项");
            require(extra.formalAppointmentDigest().equals(ListingHandoffOpenMaterialsInventory.caseDigest("FUTURE_FORMAL_APPOINTMENT",
                    department.scope().nonce(),java.util.List.of(ListingHandoffOpenMaterialsInventory.frame(
                            "handoff-appt-next",91101,5,planned,day,"4".repeat(64))))),"须仅包含真未来正式预约，不含过期或取消");
            writeCase(path.resolve("listing-case-proof.json"),json.writeValueAsString(extra));
            System.out.println("HANDOFF_REAL_LISTING_DATABASE_CASE_PROOF_NO_MATERIAL_OK");
            return;
        }
        var proof=source.proveDepartedCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                "fixture-listing-case",listing.getPrivate(),gate,java.time.Clock.systemUTC());
        long member=Long.parseLong(System.getenv().getOrDefault("BK_JOINT_ORIGIN_MEMBERSHIP","1"));
        require(count.get()==2 && proof.store().originMembership()==member && proof.store().mappingRevision()==1,"两个活性轮次及原冻结来源");
        try {
            source.proveDepartedCase(department,"fixture-marketing-case",authority,permit,"scope",auth,
                    "fixture-listing-case",listing.getPrivate(),challenge->null,java.time.Clock.systemUTC());
            throw new AssertionError("却接受了未实时核验的旧读许可");
        } catch (AuthzException expected) { }
        writeCase(path.resolve("listing-case-proof.json"),json.writeValueAsString(proof));
        System.out.println("HANDOFF_REAL_LISTING_DATABASE_CASE_PROOF_NO_MATERIAL_OK");
    }

    private static java.nio.file.Path waitCase(java.nio.file.Path path,int seconds) throws Exception {
        long end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        while (!java.nio.file.Files.isRegularFile(path) && System.nanoTime()<end) Thread.sleep(25);
        if (!java.nio.file.Files.isRegularFile(path)) throw new AssertionError("案卷门店握手逾期："+path.getFileName());
        return path;
    }

    private static void writeCase(java.nio.file.Path path,String value) throws Exception {
        var tmp=path.resolveSibling(path.getFileName()+".tmp");
        java.nio.file.Files.writeString(tmp,value);
        java.nio.file.Files.move(tmp,path,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static AuthzRequestScope.Scope signedScope(long actor, long storeOrg, long store, boolean permitted) throws Exception {
        return signedScope(actor,storeOrg,store,permitted,101);
    }

    private static AuthzRequestScope.Scope signedScope(long actor,long storeOrg,long store,boolean permitted,long company) throws Exception {
        return signedScope(actor,storeOrg,store,permitted,company,true);
    }

    private static AuthzRequestScope.Scope signedScope(long actor,long storeOrg,long store,boolean permitted,long company,boolean appointments) throws Exception {
        var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var name = Long.toString(actor);
        var now = Instant.now();
        long sec = now.getEpochSecond();
        String audience = ListingRegistrationStoreReceipt.CALLER;
        String hash = "1".repeat(64);
        String request = java.util.UUID.randomUUID().toString();
        String nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        List<String> scopes=permitted
                ? (appointments?List.of("listing.read","listing.viewing.appointment.read.own"):List.of("listing.read"))
                : List.of("listing.write");
        var ids = Map.of("COMPANY", company, "BROKER", 41L, "ORG_STORE", storeOrg, "STORE", store);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(name, 1, 1, false, scopes,
                null, ids, AuthzContract.ALGORITHM, "auth", null), key.getPrivate());
        var signedHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(name, 1, 1, signedHash, scopes, audience,
                request, null, null, hash, hash, nonce, sec, sec+30, sec+30, ids, AuthzContract.ALGORITHM, "auth", null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(name, 1, 1, AuthorizationStatus.ACTIVE,
                signedHash, sec, sec+25, nonce, AuthzContract.ALGORITHM, "auth", null), key.getPrivate());
        return AuthzRequestScope.verifyAndOpenForwarded(new AuthzResponse(snapshot, context, freshness),
                audience, Map.of("auth", key.getPublic()), now);
    }

    private static void require(boolean matched, String message) {
        if (!matched) throw new AssertionError(message);
    }
}
