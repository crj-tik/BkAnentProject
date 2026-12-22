package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MarketingHrFirstImageSelectionsTest {
    @Test
    void exactOriginalStoreSelectionsRejectMissingExtraDriftAndWrongActor() {
        var database=new JdbcDataSource();
        database.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var jdbc=new JdbcTemplate(database);
        for(var table:List.of("marketing_draft_image_selection","marketing_draft_derivative_selection"))
            jdbc.execute("CREATE TABLE "+table+"(draft_content_id VARCHAR(40),draft_revision_no BIGINT,image_uuid CHAR(36),"
                    +"selected_image_revision BIGINT,selected_image_hash CHAR(64),selected_by BIGINT,"
                    +"PRIMARY KEY(draft_content_id,draft_revision_no,image_uuid))");
        String draft="mwd-"+UUID.randomUUID(),unrelated="mwd-"+UUID.randomUUID();
        var a=new MarketingHrFirstImageSelections.Choice(draft,1,UUID.randomUUID().toString(),2,"a".repeat(64));
        var b=new MarketingHrFirstImageSelections.Choice(draft,1,UUID.randomUUID().toString(),3,"b".repeat(64));
        var outside=new MarketingHrFirstImageSelections.Choice(unrelated,1,UUID.randomUUID().toString(),1,"c".repeat(64));
        var expected=List.of(a,b);
        String root="marketing_draft_image_selection";
        insert(jdbc,root,b,103);
        insert(jdbc,root,outside,105);
        fails(jdbc,expected); // 漏一张不能把其余当闭合。
        insert(jdbc,root,a,103);
        MarketingHrFirstImageSelections.requireExact(jdbc,103,expected);
        jdbc.update("UPDATE "+root+" SET selected_by=105 WHERE image_uuid=?",a.image());
        fails(jdbc,expected);
        jdbc.update("UPDATE "+root+" SET selected_by=103,selected_image_revision=4 WHERE image_uuid=?",a.image());
        fails(jdbc,expected);
        jdbc.update("UPDATE "+root+" SET selected_image_revision=2,selected_image_hash=? WHERE image_uuid=?","d".repeat(64),a.image());
        fails(jdbc,expected);
        jdbc.update("UPDATE "+root+" SET selected_image_hash=? WHERE image_uuid=?",a.hash(),a.image());
        jdbc.update("UPDATE "+root+" SET selected_by=103 WHERE image_uuid=?",outside.image());
        fails(jdbc,expected); // 原人在别稿尚余选择，不能当作本案图片。
        jdbc.update("UPDATE "+root+" SET selected_by=105 WHERE image_uuid=?",outside.image());
        insert(jdbc,"marketing_draft_derivative_selection",a,103);
        fails(jdbc,expected); // 原图外键不能拿衍生选用替代。
        jdbc.update("DELETE FROM marketing_draft_derivative_selection");
        MarketingHrFirstImageSelections.requireExact(jdbc,103,expected);
    }

    private static void insert(JdbcTemplate jdbc,String table,MarketingHrFirstImageSelections.Choice choice,long actor){
        jdbc.update("INSERT INTO "+table+" VALUES (?,?,?,?,?,?)",choice.content(),choice.draftVersion(),choice.image(),
                choice.imageVersion(),choice.hash(),actor);
    }

    private static void fails(JdbcTemplate jdbc,List<MarketingHrFirstImageSelections.Choice> expected){
        assertThatThrownBy(()->MarketingHrFirstImageSelections.requireExact(jdbc,103,expected))
                .isInstanceOfSatisfying(AuthzException.class,e->
                    org.assertj.core.api.Assertions.assertThat(e.code()).isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE));
    }
}
