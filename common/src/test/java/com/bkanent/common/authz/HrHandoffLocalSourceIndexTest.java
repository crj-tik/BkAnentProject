package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import java.security.KeyPairGenerator;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class HrHandoffLocalSourceIndexTest {
    @Test void controlledDomainSignedPagesPersistLocalOpaquePhysicalBindingWithoutBusinessEffect() throws Exception{
        var db=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:source-index-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        var ddl=java.nio.file.Path.of("../sql/migrations/20261225_hr_local_source_index.sql");
        for(var sql:java.nio.file.Files.readString(ddl).replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\\s*\\n"))
            if(!sql.isBlank())db.execute(sql);
        var keys=KeyPairGenerator.getInstance("Ed25519");var m=keys.generateKeyPair();var a=keys.generateKeyPair();var d=keys.generateKeyPair();
        var market=new Pin("market",m.getPublic());var auth=new Pin("auth",a.getPublic());var source=new Pin("agent",d.getPublic());
        var target=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),11,100,101,digest("case")),881,1,digest("frozen"));
        var domain=Domain.AGENT;var now=Clock.fixed(Instant.ofEpochSecond(1730000000),ZoneOffset.UTC);
        var family=Family.AGENT_RECOVERY_AND_OTHER_WORK;
        var items=new ArrayList<Item>();var members=new ArrayList<HrHandoffLocalSourceIndex.Member>();
        for(int n=1;n<=65;n++){
            var item=new Item(String.format("%064x",n),digest("version:"+n));items.add(item);
            members.add(new HrHandoffLocalSourceIndex.Member(family,item,null,"STORE_SAVE_RUN",List.of("run-"+n,"request-"+n)));
        }
        var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==domain)
                .map(f->new FamilyCut(f,digest("coverage:"+f.name()),f==family?items:List.of())).toList();
        var peer=ControlledHrDomainSourceFixture.create(target,domain,market,m.getPrivate(),source,d.getPrivate(),auth,a.getPrivate(),now,cuts);
        var index=new HrHandoffLocalSourceIndex(db,domain,source,now);
        var publication=new HrHandoffLocalSourcePublication(domain,index,source,d.getPrivate(),now);
        var read=new java.util.concurrent.atomic.AtomicInteger();
        var published=publication.publish(peer.observation(),()->{
            read.incrementAndGet();return new HrHandoffLocalSourcePublication.LocalCut(cuts,members,List.of());
        });
        assertEquals(2,read.get());assertEquals(4,published.pages());assertEquals(65,db.queryForObject("SELECT COUNT(*) FROM hr_local_source_member",Integer.class));
        assertEquals("SEALED",db.queryForObject("SELECT status FROM hr_local_source_capture WHERE capture_id=?",String.class,published.capture().toString()));
        var root=published.root();
        // 同一完整本库历史证明仅可通过同案/原capture读取；不赋予任何现行办理权。
        var recovered=new HrHandoffLocalSourceIndex(db,domain,source,now);
        var actual=new ArrayList<HrHandoffLocalSourceIndex.Member>();
        for(int offset=0;offset<items.size();offset+=HrHandoffJdbcPages.PAGE_SIZE)
            actual.addAll(recovered.page(target,published.capture(),root,family,offset,()->{}).members());
        assertEquals(members,actual);
        assertThrows(AuthzException.class,()->recovered.page(new Target(target.source(),881,2,target.manifestDigest()),published.capture(),root,family,0,()->{}));
        assertThrows(AuthzException.class,()->recovered.page(target,UUID.randomUUID(),root,family,0,()->{}));
    }
}
