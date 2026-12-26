package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Listing/Marketing/Agent各自业务库的同案盘点页及最小物理定位。不是一般的资源目录或当前授权。 */
public final class HrHandoffLocalSourceIndex {
    public record Member(Family family,Item item,HrHandoffStoreDraftJoin.Link link,String kind,List<String> locators){
        public Member{
            AuthzContract.require(family!=null&&item!=null&&kind!=null&&kind.matches("[A-Z][A-Z0-9_]{0,31}")
                    &&locators!=null&&!locators.isEmpty()&&locators.size()<=8
                    &&locators.stream().allMatch(s->s!=null&&s.matches("[A-Za-z0-9._:/-]{1,128}"))
                    &&(link==null||link.item().equals(item.opaqueRef())));
            locators=List.copyOf(locators);
        }
    }
    public record Page(Family family,String coverage,int from,int total,long observed,List<Member> members){
        public Page{members=List.copyOf(members);}
    }
    private record FamilyState(String coverage,int expected,int written){}
    private final JdbcTemplate jdbc;
    private final Domain domain;
    private final Pin pin;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    public HrHandoffLocalSourceIndex(JdbcTemplate jdbc,Domain domain,Pin pin,Clock clock){
        if(domain==null||domain==Domain.CUSTOMER)throw conflict();
        this.jdbc=Objects.requireNonNull(jdbc);this.domain=domain;this.pin=Objects.requireNonNull(pin);this.clock=Objects.requireNonNull(clock);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    public UUID store(Target t,SourceSeal original,HrHandoffDomainAnchor anchor,List<Member> physical,Runnable requireCurrent){
        outside();Objects.requireNonNull(requireCurrent).run();
        if(original==null||anchor==null||physical==null||original.domain()!=domain||anchor.domain()!=domain)throw conflict();
        var captured=original.nonce();var now=clock.instant();original.verify(domain,caseKey(t.source(),t.originalStore()),captured,pin,now);
        anchor.verify(t,pin,now);
        if(!anchor.capture().equals(captured)||!anchor.root().equals(original.stableDigest())||anchor.observed()!=original.issued())throw conflict();
        var members=physical.stream().sorted(Comparator.comparing((Member m)->m.family().ordinal()).thenComparing(m->m.item().opaqueRef())).toList();
        if(members.stream().anyMatch(m->m.family().domain()!=domain)||members.stream().map(m->m.item().opaqueRef()).distinct().count()!=members.size())throw conflict();
        for(var f:original.cuts()){
            var exact=members.stream().filter(m->m.family()==f.family()).toList();
            if(!f.items().equals(exact.stream().map(Member::item).toList())
                    ||!f.storeDraftLinks().equals(exact.stream().map(Member::link).filter(Objects::nonNull).toList()))throw conflict();
        }
        step(requireCurrent,()->{
            one("""
                INSERT INTO hr_local_source_capture(capture_id,case_ref,version_no,domain_name,target_digest,source_root,recorded_epoch,anchor_evidence,status)
                VALUES(?,?,?,?,?,?,?,?,'BUILDING')
                """,captured.toString(),t.source().caseRef().toString(),t.version(),domain.name(),t.binding(),anchor.root(),now.getEpochSecond(),encode(anchor));
            for(var f:original.cuts())one("INSERT INTO hr_local_source_family(capture_id,family_no,coverage,expected_count,written_count) VALUES(?,?,?,?,0)",
                    captured.toString(),f.family().ordinal(),f.coverageRevision(),f.items().size());
        });
        int cursor=0;
        for(var f:original.cuts()){
            for(int offset=0;offset<f.items().size();){
                int amount=Math.min(HrHandoffJdbcPages.PAGE_SIZE,f.items().size()-offset);int from=offset;
                var page=members.subList(cursor,cursor+amount);
                step(requireCurrent,()->{
                    header(t,captured,anchor.root(),"BUILDING");
                    var state=family(captured,f.family());
                    if(state.expected()!=f.items().size()||state.written()!=from||!state.coverage().equals(f.coverageRevision()))throw conflict();
                    var args=new ArrayList<Object[]>();
                    for(int n=0;n<page.size();n++){
                        var m=page.get(n);var link=m.link();
                        args.add(new Object[]{captured.toString(),f.family().ordinal(),from+n,m.item().opaqueRef(),m.item().versionDigest(),
                                link==null?null:link.listing(),link==null?null:link.pair(),m.kind(),encode(m.locators())});
                    }
                    int[] inserted=jdbc.batchUpdate("""
                        INSERT INTO hr_local_source_member(capture_id,family_no,ordinal_no,opaque_ref,version_digest,link_listing,link_pair,local_kind,locators_json)
                        VALUES(?,?,?,?,?,?,?,?,?)
                        """,args);
                    if(inserted.length!=amount||Arrays.stream(inserted).anyMatch(n->n!=1)||!page.equals(rows(captured,f.family(),from,amount)))throw conflict();
                    one("UPDATE hr_local_source_family SET written_count=? WHERE capture_id=? AND family_no=? AND written_count=?",
                            from+amount,captured.toString(),f.family().ordinal(),from);
                });
                cursor+=amount;offset+=amount;
            }
        }
        if(cursor!=members.size())throw conflict();
        step(requireCurrent,()->{
            header(t,captured,anchor.root(),"BUILDING");
            for(var f:original.cuts()){
                var actual=family(captured,f.family());
                if(actual.expected()!=f.items().size()||actual.written()!=actual.expected()||!actual.coverage().equals(f.coverageRevision()))throw conflict();
            }
            one("UPDATE hr_local_source_capture SET status='SEALED' WHERE capture_id=? AND status='BUILDING'",captured.toString());
        });
        return captured;
    }
    public Page page(Target t,UUID capture,String root,Family f,int from,Runnable requireCurrent){
        outside();Objects.requireNonNull(requireCurrent).run();
        if(f==null||f.domain()!=domain||from<0||from%HrHandoffJdbcPages.PAGE_SIZE!=0)throw conflict();
        var result=tx.execute(status->{
            var anchor=header(t,capture,root,"SEALED");var state=family(capture,f);
            if(state.expected()!=state.written()||from>state.expected()||(state.expected()>0&&from>=state.expected()))throw conflict();
            var page=rows(capture,f,from,Math.min(HrHandoffJdbcPages.PAGE_SIZE,state.expected()-from));
            if(page.size()!=Math.min(HrHandoffJdbcPages.PAGE_SIZE,state.expected()-from))throw conflict();
            return new Page(f,state.coverage(),from,state.expected(),anchor.observed(),page);
        });
        requireCurrent.run();return Objects.requireNonNull(result);
    }
    public HrHandoffManifestPage provePage(Target t,UUID capture,String root,Family f,int from,Runnable requireCurrent,PrivateKey signer){
        var page=page(t,capture,root,f,from,requireCurrent);requireCurrent.run();
        var proof=HrHandoffManifestPage.sign(t,capture,f,root,page.coverage(),from,page.total(),page.members().stream().map(Member::item).toList(),
                page.members().stream().map(Member::link).filter(Objects::nonNull).toList(),page.observed(),clock.instant(),pin.id(),signer);
        proof.verify(t,pin,clock.instant());return proof;
    }
    private HrHandoffDomainAnchor header(Target t,UUID id,String root,String stage){
        var rows=jdbc.query("""
                SELECT case_ref,version_no,domain_name,target_digest,source_root,recorded_epoch,anchor_evidence,status
                FROM hr_local_source_capture WHERE capture_id=? FOR UPDATE
                """,(r,n)->{
            if(!t.source().caseRef().toString().equals(r.getString(1))||t.version()!=r.getLong(2)||!domain.name().equals(r.getString(3))
                    ||!t.binding().equals(r.getString(4))||!root.equals(r.getString(5))||!stage.equals(r.getString(8)))throw conflict();
            var anchor=decodeAnchor(r.getString(7));anchor.verify(t,pin,Instant.ofEpochSecond(r.getLong(6)));
            if(anchor.domain()!=domain||!anchor.root().equals(root)||!anchor.capture().equals(id))throw conflict();
            return anchor;
        },id.toString());
        if(rows.size()!=1)throw conflict();return rows.get(0);
    }
    private FamilyState family(UUID id,Family f){
        var rows=jdbc.query("SELECT coverage,expected_count,written_count FROM hr_local_source_family WHERE capture_id=? AND family_no=? FOR UPDATE",
                (r,n)->new FamilyState(r.getString(1),r.getInt(2),r.getInt(3)),id.toString(),f.ordinal());
        if(rows.size()!=1)throw conflict();return rows.get(0);
    }
    private List<Member> rows(UUID id,Family f,int from,int count){
        return jdbc.query("""
                SELECT ordinal_no,opaque_ref,version_digest,link_listing,link_pair,local_kind,locators_json FROM hr_local_source_member
                WHERE capture_id=? AND family_no=? AND ordinal_no>=? AND ordinal_no<? ORDER BY ordinal_no
                """,(r,n)->{
            if(r.getInt(1)!=from+n)throw conflict();
            var item=new Item(r.getString(2),r.getString(3));
            var link=r.getString(4)==null?null:new HrHandoffStoreDraftJoin.Link(item.opaqueRef(),r.getString(4),r.getString(5));
            return new Member(f,item,link,r.getString(6),decodeLocators(r.getString(7)));
        },id.toString(),f.ordinal(),from,Math.addExact(from,count));
    }
    private void step(Runnable current,Runnable work){
        current.run();tx.executeWithoutResult(status->{work.run();current.run();});
    }
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private void outside(){if(TransactionSynchronizationManager.isActualTransactionActive())throw conflict();}
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}}
    private HrHandoffDomainAnchor decodeAnchor(String wire){try{return json.readValue(wire,HrHandoffDomainAnchor.class);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}}
    private List<String> decodeLocators(String wire){try{return json.readValue(wire,new com.fasterxml.jackson.core.type.TypeReference<List<String>>(){});}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
