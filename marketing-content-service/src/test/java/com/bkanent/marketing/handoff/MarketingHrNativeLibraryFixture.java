package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** 合成 HR 入站根，不代替独立真实入站联验；本用例聚焦图库实体与其原始签名写入口。 */
public final class MarketingHrNativeLibraryFixture {
    public static Target caseFixture(JdbcTemplate jdbc,long actor,long receiver){
        var c=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),11,actor,receiver,"1".repeat(64));
        jdbc.update("""
            INSERT INTO marketing_hr_handoff_request(caller,external_request_id,case_ref,body_digest,reason_digest,company_id,kind,outgoing_user_id,
                proposed_receiver_user_id,case_state,registered_ms) VALUES('hr-system',?,?,?,?,11,'TRANSFER',?,?,'PENDING_SOURCE_VERIFICATION',?)
            """,UUID.randomUUID().toString(),c.caseRef().toString(),c.registeredDigest(),"2".repeat(64),actor,receiver,System.currentTimeMillis());
        return new Target(c,111,1,"3".repeat(64));
    }
    public static List<Item> all(JdbcTemplate jdbc,Target target){
        var reader=new MarketingHrNativeLibraryCoverage(jdbc,11);var good=reader.observe(target);
        assertTrue(good.knownNonemptyNativeLibrary());assertEquals(3,good.observed());assertEquals(0,good.unknown());
        assertEquals(3,good.items().size());
        assertEquals(111L,reader.verifiedOriginalStore(target.source()));
        var foreign=reader.observe(new Target(target.source(),222,1,target.manifestDigest()));
        assertFalse(foreign.knownNonemptyNativeLibrary());assertEquals(3,foreign.unknown());assertTrue(foreign.items().isEmpty());
        var c=target.source();
        assertThrows(AuthzException.class,()->reader.observe(new Target(new HrHandoffCustomerOriginRpc.CaseSource(c.caseRef(),11,c.outgoing(),99,c.registeredDigest()),111,1,target.manifestDigest())));
        return good.items();
    }
    public static void unknown(JdbcTemplate jdbc,Target t,int minimum){
        var got=new MarketingHrNativeLibraryCoverage(jdbc,11).observe(t);
        assertFalse(got.knownNonemptyNativeLibrary());assertTrue(got.unknown()>=minimum);assertEquals(3,got.items().size());
        assertNull(new MarketingHrNativeLibraryCoverage(jdbc,11).verifiedOriginalStore(t.source()),"有未归属素材，不能选某个看起来相似的原店");
    }
}
