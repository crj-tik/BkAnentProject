package com.bkanent.customer.service;

import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 仅启动隔离桥的 Customer Reader；真实库用户只能 SELECT，文件只含短期签名摘要。 */
final class PackagedCustomerHandoffInquiryCase {
    public static void main(String[] args) throws Exception {
        var bridge=Path.of(args[0]);
        var db=new DriverManagerDataSource(args[1],"bk_sale_customer_reader",System.getenv("BK_CASE_CUSTOMER_READ_PW"));
        var jdbc=new JdbcTemplate(db);
        var source=new CustomerHandoffInquiryCase(jdbc);
        if ("blocked".equals(args[2])) {
            var facts=new CustomerInquiryHandoffFacts(jdbc);
            if (!facts.inspect(new CustomerInquiryHandoffFacts.StoreScope(100,101,501,1,41)).blocked())
                throw new AssertionError("历史未证咨询不能形成空或部分签发");
            System.out.println("HANDOFF_CUSTOMER_UNPROVEN_ORIGIN_FAILS_CLOSED_OK");
            return;
        }
        String prefix="1".equals(System.getenv("BK_HANDOFF_JOINT_CASE"))?"customer-":"";
        var json=new ObjectMapper();
        var keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        write(bridge.resolve("customer-case-public"),ServiceIdentityCrypto.encodePublicKey(keys.getPublic()));
        var market=ServiceIdentityCrypto.decodePublicKey(read(bridge.resolve("marketing-case-public"),200));
        var auth=ServiceIdentityCrypto.decodePublicKey(read(bridge.resolve("case-auth-public"),120));
        var department=json.readValue(read(bridge.resolve("marketing-case-proof.json"),15),HandoffFinalizeCaseEvidence.DepartmentProof.class);
        var permit=json.readValue(read(bridge.resolve(prefix+"case-read-permit.json"),5),HandoffFinalizeCaseEvidence.ReadPermit.class);
        var count=new AtomicInteger();
        CustomerHandoffInquiryCase.Gate gate=challenge -> {
            try {
                int n=count.incrementAndGet();
                write(bridge.resolve(prefix+"read-challenge-"+n),challenge.toString());
                return new CustomerHandoffInquiryCase.Live(
                        json.readValue(read(bridge.resolve(prefix+"read-marketing-"+n+".json"),4),HandoffFinalizeCaseEvidence.LiveCheck.class),
                        json.readValue(read(bridge.resolve(prefix+"read-auth-"+n+".json"),4),HandoffFinalizeCaseEvidence.LiveCheck.class));
            } catch (Exception e) { throw new IllegalStateException("隔离同案实时签名失败",e); }
        };
        if ("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ASSET_ENUM"))) {
            var receipts=new CustomerInquiryCommandReceiptStore(jdbc,json);
            // 仅合成桥用同一确切签发时钟，随后在实际到期边界专测拒绝。
            var fixtureClock=Clock.fixed(java.time.Instant.ofEpochSecond(permit.issuedAt()),java.time.ZoneOffset.UTC);
            boolean moved="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ASSET_MOVE"));
            var request=json.readValue(read(bridge.resolve("customer-assets-request.json"),5),
                    HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest.class);
            if (moved) {
                try {
                    source.enumerateDepartedOpenAssets(department,permit,request,"fixture-marketing-case",market,"scope",auth,
                            "fixture-customer-case",keys.getPrivate(),ignored->{throw new AssertionError("旧离职入口不得接触调店票");},fixtureClock,receipts);
                    throw new AssertionError("调店短票不得借用旧离职入口");
                } catch (AuthzException rejected) {
                    if (rejected.code()!=com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED) throw rejected;
                }
            }
            var proof=readAssets(source,moved,department,permit,request,market,auth,keys.getPrivate(),gate,fixtureClock,receipts);
            try {
                readAssets(source,moved,department,permit,request,market,auth,keys.getPrivate(),
                        ignored->{throw new AssertionError("短票到期不得触及活票或数据库");},
                        Clock.fixed(java.time.Instant.ofEpochSecond(permit.expiresAt()),java.time.ZoneOffset.UTC),receipts);
                throw new AssertionError("资产读在短票到期边界必须拒绝");
            } catch (AuthzException rejected) {
                if (rejected.code()!=com.bkanent.common.authz.AuthzErrorCode.EXPIRED) throw rejected;
                System.out.println("HANDOFF_CUSTOMER_ORIGINAL_ASSET_PERMIT_EXPIRED_DENIED_NATIVE_OK");
            }
            var old=HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(department,99101,"fixture-customer-case",keys.getPrivate());
            if (proof.items().size()!=1 || !old.equals(proof.items().get(0).opaqueRef()))
                throw new AssertionError("旧店只见确证旧资产；新店首接不能跟随归因日混入");
            write(bridge.resolve("customer-assets-proof.json"),json.writeValueAsString(proof));
            var missing=json.readValue(read(bridge.resolve("customer-assets-invalid-request.json"),5),
                    HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest.class);
            try {
                readAssets(source,moved,department,permit,missing,market,auth,keys.getPrivate(),gate,fixtureClock,receipts);
                throw new AssertionError("缺原店证据不得签发或当成空");
            } catch (AuthzException rejected) {
                if (rejected.code()!=com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE) throw rejected;
                write(bridge.resolve("customer-assets-invalid-denied"),rejected.code().name());
            }
            if (count.get()!=3) throw new AssertionError("正读两次活票，缺证只在首次真读拒绝");
            System.out.println("HANDOFF_CUSTOMER_REAL_COLD_OPEN_INQUIRY_CASE_PROOF_OK");
            System.out.println("HANDOFF_CUSTOMER_ORIGINAL_ASSET_TWO_STORES_MISSING_BLOCKED_NATIVE_OK");
            if (moved) System.out.println("HANDOFF_CUSTOMER_ACTIVE_STORE_MOVE_ASSET_OLD_ONLY_COLD_OK");
            return;
        }
        if ("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_OPEN_ENUM"))) {
            for (int round=1;round<=3;round++) {
                var request=json.readValue(read(bridge.resolve("customer-open-request-"+round+".json"),5),
                        HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest.class);
                var proof=source.enumerateDepartedOpen(department,permit,request,"fixture-marketing-case",market,"scope",auth,
                        "fixture-customer-case",keys.getPrivate(),gate,Clock.systemUTC());
                if (proof.items().size()!=(round==3?0:2)) throw new AssertionError("仅本店当前开放与跟进，旧其他店不可露");
                String safe=json.writeValueAsString(proof);
                if (safe.contains("99101") || safe.contains("99104") || safe.contains("profile") || safe.contains("listingId"))
                    throw new AssertionError("开户及咨询原号不得披露");
                write(bridge.resolve("customer-open-proof-"+round+".json"),safe);
                if (round==2) {
                    write(bridge.resolve("customer-open-candidate-close"),"ready");
                    read(bridge.resolve("customer-open-candidate-closed"),4);
                }
            }
            write(bridge.resolve("customer-open-legacy-ready"),"ready");
            read(bridge.resolve("customer-open-legacy-restored"),4);
            var stale=json.readValue(read(bridge.resolve("customer-open-invalid-request.json"),5),
                    HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest.class);
            try {
                source.enumerateDepartedOpen(department,permit,stale,"fixture-marketing-case",market,"scope",auth,
                        "fixture-customer-case",keys.getPrivate(),gate,Clock.systemUTC());
                throw new AssertionError("历史缺证开放不能被误算为空");
            } catch (AuthzException rejected) {
                if (rejected.code()!=com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE) throw rejected;
                write(bridge.resolve("customer-open-invalid-denied"),rejected.code().name());
            }
            if (count.get()!=7) throw new AssertionError("开放全量需双重真实活复核");
            System.out.println("HANDOFF_CUSTOMER_ENUM_TWO_CURRENT_EMPTY_LEGACY_BLOCKED_NATIVE_OK");
            return;
        }
        String wire;
        if ("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ITEM"))) {
            var selected=json.readValue(read(bridge.resolve("customer-selected-request.json"),5),HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest.class);
            var wrong=json.readValue(read(bridge.resolve("customer-wrong-request.json"),5),HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest.class);
            var proof=source.inspectSelectedDeparted(department,permit,selected,"fixture-marketing-case",market,"scope",auth,
                    "fixture-customer-case",keys.getPrivate(),gate,Clock.systemUTC());
            try {
                source.inspectSelectedDeparted(department,permit,wrong,"fixture-marketing-case",market,"scope",auth,
                        "fixture-customer-case",keys.getPrivate(),gate,Clock.systemUTC());
                throw new AssertionError("不同原房源版不得得到单项证");
            } catch (AuthzException denied) {
                if (denied.code()!=com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE)
                    throw new AssertionError("反例须实际读源拒，不能用中断掩饰",denied);
            }
            if (count.get()!=3) throw new AssertionError("单项两次真活、错项一次活但库拒");
            wire=json.writeValueAsString(proof);
            var fields=new HashSet<String>();
            json.readTree(wire).fieldNames().forEachRemaining(fields::add);
            if (!fields.equals(Set.of("selectionHash","opaqueRef","versionDigest","keyId","signature"))) {
                throw new AssertionError("接任证明不可包含原咨询号或客户档案");
            }
            System.out.println("HANDOFF_CUSTOMER_EXACT_ITEM_COLD_PROOF_WRONG_VERSION_DENIED_OK");
        } else {
            var proof=source.inspectDeparted(department,permit,"fixture-marketing-case",market,"scope",auth,"fixture-customer-case",
                    keys.getPrivate(),gate,Clock.systemUTC());
            if (count.get()!=2) throw new AssertionError("读前和读后分别要求活票");
            wire=json.writeValueAsString(proof);
            var fields=new HashSet<String>();
            json.readTree(wire).fieldNames().forEachRemaining(fields::add);
            if (!fields.equals(Set.of("permitHash","inquiryDigest","keyId","signature"))
                    || !proof.inquiryDigest().matches("[a-f0-9]{64}")) throw new AssertionError("摘要不可携个案明细");
        }
        write(bridge.resolve("customer-case-proof.json"),wire);
        System.out.println("HANDOFF_CUSTOMER_REAL_COLD_OPEN_INQUIRY_CASE_PROOF_OK");
        if ("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_RECEIPT"))) {
            var refreshed=json.readValue(read(bridge.resolve("customer-review-selected.json"),5),
                    HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest.class);
            count.set(7);
            var review=source.inspectSelectedDeparted(department,permit,refreshed,"fixture-marketing-case",market,"scope",auth,
                    "fixture-customer-case",keys.getPrivate(),gate,Clock.systemUTC());
            if (count.get()!=9) throw new AssertionError("补充复核必须由 Customer 再读两份真实快照");
            write(bridge.resolve("customer-review-proof.json"),json.writeValueAsString(review));
            System.out.println("HANDOFF_CUSTOMER_SUPPLEMENT_REVIEW_FRESH_NATIVE_ITEM_OK");
        }
    }

    private static HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof readAssets(CustomerHandoffInquiryCase source,boolean moved,
            HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest request,java.security.PublicKey marketing,java.security.PublicKey auth,
            java.security.PrivateKey customer,CustomerHandoffInquiryCase.Gate gate,Clock clock,CustomerInquiryCommandReceiptStore receipts) {
        return moved?source.enumerateMovedOpenAssets(department,permit,request,"fixture-marketing-case",marketing,"scope",auth,
                "fixture-customer-case",customer,gate,clock,receipts)
                :source.enumerateDepartedOpenAssets(department,permit,request,"fixture-marketing-case",marketing,"scope",auth,
                "fixture-customer-case",customer,gate,clock,receipts);
    }

    private static void write(Path file,String value) throws Exception {
        var tmp=Files.createTempFile(file.getParent(),"inquiry-proof-",".tmp");
        Files.writeString(tmp,value);
        Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE);
    }

    private static String read(Path file,int seconds) throws Exception {
        long end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        while (!Files.isRegularFile(file) && System.nanoTime()<end) Thread.sleep(20);
        if (!Files.isRegularFile(file)) throw new AssertionError("真实同案桥接未取得："+file.getFileName());
        return Files.readString(file);
    }
}
