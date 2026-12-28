package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 冻结合同金额版本与签约日双侧费率/业绩归属；成交不得回取当前费率或当前门店。 */
@Service
public class ListingCommissionTerms {
    static final String POLICY_ID = "listing-default-fee-v1";
    static final long POLICY_VERSION = 1L;
    static final int DEFAULT_RATE_BPS = 150;
    private final JdbcTemplate jdbc;
    @Value("${listing.commission.freeze-enabled:false}")
    private boolean freezeEnabled;

    public ListingCommissionTerms(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public boolean freezeEnabled() { return freezeEnabled; }

    void requireDayProof(Object prepared) {
        if (freezeEnabled && prepared == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    boolean freeze(long listing, String signing, String hold, Long company, String day,
                long buyer, long buyerBroker, ListingRegistrationDayStoreReceipt.Store buyerStore,
                long seller, long sellerBroker, ListingRegistrationDayStoreReceipt.Store sellerStore,
                BigDecimal amount, byte[] declarationsHash, String signedDayTicket, long registered) {
        // 无费率提报的历史入口或隔离夹具仍采用已明确的默认政策。
        return freeze(listing,signing,hold,company,day,buyer,buyerBroker,buyerStore,seller,sellerBroker,sellerStore,
                amount,declarationsHash,signedDayTicket,registered,DEFAULT_RATE_BPS,DEFAULT_RATE_BPS);
    }

    /** 正式发起事务在同一原房锁内选定两侧费率；后续补正只复用冻结链。 */
    boolean freeze(long listing, String signing, String hold, Long company, String day,
                long buyer, long buyerBroker, ListingRegistrationDayStoreReceipt.Store buyerStore,
                long seller, long sellerBroker, ListingRegistrationDayStoreReceipt.Store sellerStore,
                BigDecimal amount, byte[] declarationsHash, String signedDayTicket, long registered,
                int buyerRateBps,int sellerRateBps) {
        if (!freezeEnabled) return false;
        requireTransaction();
        if (company == null || company <= 0 || listing <= 0 || buyer <= 0 || buyerBroker <= 0 ||
                seller <= 0 || sellerBroker <= 0 || buyerStore == null || sellerStore == null ||
                signedDayTicket == null || signedDayTicket.isBlank() || buyerRateBps<0 || buyerRateBps>10000 || sellerRateBps<0 || sellerRateBps>10000 ||
                (buyer == seller && (buyerBroker != sellerBroker || !buyerStore.equals(sellerStore)))) throw conflict();
        var date=LocalDate.parse(day);
        // 签名票据只保留摘要；不存可携带授权的原始凭证。
        var row=new Row(new Frozen(signing,listing,1,1,company,buyer,buyerBroker,buyerStore.organization(),
                buyerStore.business(),seller,sellerBroker,sellerStore.organization(),sellerStore.business(),
                POLICY_ID,POLICY_VERSION,buyerRateBps,sellerRateBps,money(amount),""),
                hold,date,hash(signedDayTicket),hex(declarationsHash),null,registered);
        if (!matchesFacts(row)) throw conflict();
        insert(row);
        return true;
    }

    boolean recordCorrection(long listing,String signing,String hold,long revision,BigDecimal amount,byte[] revisionDigest,long recorded) {
        requireTransaction();
        var rows=rows(signing);
        // 旧无来源合同即使完成补正，也不能以今日默认费率补造曾经签约的冻结事实。
        if (rows.isEmpty()) return false;
        var previous=rows.get(rows.size()-1);
        var f=previous.frozen();
        if (!validChain(rows) || f.listingId()!=listing || !previous.hold().equals(hold)
                || revision<=f.factsRevision()) throw conflict();
        var next=new Row(new Frozen(signing,listing,f.termsVersion()+1,revision,f.companyId(),f.buyerActor(),
                f.buyerBroker(),f.buyerStoreOrg(),f.buyerStoreBusiness(),f.sellerActor(),f.sellerBroker(),
                f.sellerStoreOrg(),f.sellerStoreBusiness(),f.policyId(),f.policyVersion(),f.buyerRateBps(),
                f.sellerRateBps(),money(amount),""),hold,previous.day(),previous.dayStoreDigest(),
                hex(revisionDigest),f.termsHash(),recorded);
        if (!matchesFacts(next)) throw conflict();
        insert(next);
        return true;
    }

    /** 必须精确匹配原获准合同版本与原主位。旧数据或无法证明的事实返回未知。 */
    public Optional<Frozen> forCompletion(long listing,String signing,String approval,String hold,long signingRevision) {
        var facts=jdbc.query("""
                SELECT a.facts_revision, r.registered_company_id
                FROM listing_signing_approval a JOIN listing_signing_registration r ON r.signing_id=a.signing_id
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.listing_id=a.listing_id
                WHERE a.listing_id=? AND a.signing_id=? AND a.approval_id=? AND a.hold_id=?
                  AND r.initial_hold_id=a.hold_id AND a.revision_after=?
                """,(rs,n)->new Approved(rs.getLong(1),rs.getObject(2,Long.class)),
                listing,signing,approval,hold,signingRevision);
        if(facts.size()!=1 || facts.get(0).company()==null)return Optional.empty();
        var rows=rows(signing);
        if (rows.isEmpty() || !validChain(rows)) return Optional.empty();
        var exact=rows.get(rows.size()-1);
        var f=exact.frozen();
        return exact.hold().equals(hold) && f.listingId()==listing && f.companyId()==facts.get(0).company()
                && f.factsRevision()==facts.get(0).revision() && matchesFacts(exact)
                ?Optional.of(f):Optional.empty();
    }

    /** 经营读源复用真实冻结链：签约未审批时也能按当前有效提交事实统计，不回查现时费率。 */
    Optional<Frozen> forReportedRegistration(long listing,String signing,String hold,long company,long factsRevision) {
        var chain=rows(signing);
        if(chain.isEmpty())return Optional.empty();
        if(!validChain(chain))throw conflict();
        var last=chain.get(chain.size()-1);var f=last.frozen();
        if(!last.hold().equals(hold)||f.listingId()!=listing||f.companyId()!=company
                ||f.factsRevision()!=factsRevision)throw conflict();
        return Optional.of(f);
    }

    private boolean matchesFacts(Row row) {
        var f=row.frozen();
        var values=jdbc.query("""
                SELECT r.registered_company_id, r.initial_hold_id,
                  CASE WHEN ?=1 THEN r.declared_price_yuan ELSE v.declared_price_yuan END,
                  CASE WHEN ?=1 THEN r.request_hash ELSE v.request_hash END
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
                LEFT JOIN listing_signing_revision v ON v.signing_id=r.signing_id AND v.listing_id=d.listing_id
                  AND v.hold_id=r.initial_hold_id AND v.revision_after=? AND v.action='RESUBMIT'
                WHERE r.signing_id=? AND d.listing_id=?
                """,(rs,n)->new ContractFact(rs.getObject(1,Long.class),rs.getString(2),rs.getBigDecimal(3),rs.getBytes(4)),
                f.factsRevision(),f.factsRevision(),f.factsRevision(),f.signingId(),f.listingId());
        if(values.size()!=1)return false;
        var fact=values.get(0);
        return Objects.equals(fact.company(),f.companyId()) && row.hold().equals(fact.hold()) && fact.amount()!=null
                && fact.amount().compareTo(f.baseAmountYuan())==0 && fact.digest()!=null
                && row.sourceDigest().equals(hex(fact.digest()));
    }

    private boolean validChain(List<Row> rows) {
        Row previous=null;
        for(Row next:rows){
            var f=next.frozen();
            if (!f.termsHash().equals(digest(next)) || !matchesFacts(next)) return false;
            if(previous==null) {
                if(f.termsVersion()!=1 || f.factsRevision()!=1 || next.previousHash()!=null) return false;
            }else{
                var p=previous.frozen();
                if(f.termsVersion()!=p.termsVersion()+1 || f.factsRevision()<=p.factsRevision() ||
                        !p.termsHash().equals(next.previousHash()) ||
                        !frozenBasis(next).equals(frozenBasis(previous))) return false;
            }
            previous=next;
        }
        return true;
    }
    private static String frozenBasis(Row row){
        var f=row.frozen();
        return String.join("\n",f.signingId(),Long.toString(f.listingId()),row.hold(),Long.toString(f.companyId()),
                row.day().toString(),Long.toString(f.buyerActor()),Long.toString(f.buyerBroker()),
                Long.toString(f.buyerStoreOrg()),Long.toString(f.buyerStoreBusiness()),Long.toString(f.sellerActor()),
                Long.toString(f.sellerBroker()),Long.toString(f.sellerStoreOrg()),Long.toString(f.sellerStoreBusiness()),
                f.policyId(),Long.toString(f.policyVersion()),Integer.toString(f.buyerRateBps()),
                Integer.toString(f.sellerRateBps()),row.dayStoreDigest());
    }
    private static String digest(Row row){
        var f=row.frozen();
        return hash(String.join("\n","listing-commission-terms:v1",frozenBasis(row),
                Long.toString(f.termsVersion()),Long.toString(f.factsRevision()),money(f.baseAmountYuan()).toPlainString(),
                row.sourceDigest(),Objects.toString(row.previousHash(),""),Long.toString(row.recorded())));
    }
    private void insert(Row row) {
        var f=row.frozen();
        jdbc.update("""
                INSERT INTO listing_commission_terms(signing_id,terms_version,facts_revision,listing_id,hold_id,
                    company_id,business_date,buyer_actor,buyer_broker,buyer_store_org,buyer_store_business,
                    seller_actor,seller_broker,seller_store_org,seller_store_business,policy_id,policy_version,
                    buyer_rate_bps,seller_rate_bps,base_amount_yuan,day_store_digest,source_digest,
                    previous_terms_hash,terms_hash,captured_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,f.signingId(),f.termsVersion(),f.factsRevision(),f.listingId(),row.hold(),f.companyId(),row.day(),
                f.buyerActor(),f.buyerBroker(),f.buyerStoreOrg(),f.buyerStoreBusiness(),f.sellerActor(),f.sellerBroker(),
                f.sellerStoreOrg(),f.sellerStoreBusiness(),f.policyId(),f.policyVersion(),f.buyerRateBps(),f.sellerRateBps(),
                f.baseAmountYuan(),row.dayStoreDigest(),row.sourceDigest(),row.previousHash(),digest(row),row.recorded());
    }
    private List<Row> rows(String signing){
        return jdbc.query("SELECT * FROM listing_commission_terms WHERE signing_id=? ORDER BY terms_version",
                (r,n)->read(r),signing);
    }
    private static Row read(ResultSet r)throws SQLException{
        return new Row(new Frozen(r.getString("signing_id"),r.getLong("listing_id"),r.getLong("terms_version"),
                r.getLong("facts_revision"),r.getLong("company_id"),r.getLong("buyer_actor"),r.getLong("buyer_broker"),
                r.getLong("buyer_store_org"),r.getLong("buyer_store_business"),r.getLong("seller_actor"),
                r.getLong("seller_broker"),r.getLong("seller_store_org"),r.getLong("seller_store_business"),
                r.getString("policy_id"),r.getLong("policy_version"),r.getInt("buyer_rate_bps"),r.getInt("seller_rate_bps"),
                r.getBigDecimal("base_amount_yuan"),r.getString("terms_hash")),r.getString("hold_id"),
                r.getDate("business_date").toLocalDate(),r.getString("day_store_digest"),r.getString("source_digest"),
                r.getString("previous_terms_hash"),r.getLong("captured_ms"));
    }
    private static BigDecimal money(BigDecimal value){
        if(value==null || value.signum()<=0)throw conflict();
        return value.setScale(2,java.math.RoundingMode.UNNECESSARY);
    }
    private static String hex(byte[] value){ return HexFormat.of().formatHex(value); }
    private static String hash(String value){ return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8)); }
    private static void requireTransaction(){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("佣金冻结必须与原交易事实同事务");
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private record Approved(long revision,Long company){}
    private record ContractFact(Long company,String hold,BigDecimal amount,byte[] digest){}
    private record Row(Frozen frozen,String hold,LocalDate day,String dayStoreDigest,String sourceDigest,String previousHash,long recorded){}
    public record Frozen(String signingId,long listingId,long termsVersion,long factsRevision,long companyId,long buyerActor,
                         long buyerBroker,long buyerStoreOrg,long buyerStoreBusiness,long sellerActor,long sellerBroker,
                         long sellerStoreOrg,long sellerStoreBusiness,String policyId,long policyVersion,int buyerRateBps,
                         int sellerRateBps,BigDecimal baseAmountYuan,String termsHash){}
}
