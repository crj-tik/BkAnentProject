package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.CampaignHash;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 核对首送冻结的原选图事实；证据不授予作品查看、使用或发布权。 */
final class MarketingHrFirstImageSelections {
    private MarketingHrFirstImageSelections(){}
    record Choice(String content,long draftVersion,String image,long imageVersion,String hash) {
        Choice {
            if(content==null||!content.matches("mwd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    ||draftVersion!=1||!uuid(image)||imageVersion<1||!hash64(hash))throw unknown();
        }
    }
    private record Physical(Choice choice,long actor){}
    private record Render(String image,long version,String sourceHash,String renderedHash,String bytesHash){}

    static List<Choice> frozen(JdbcTemplate jdbc,String content,JsonNode reviewed){
        JsonNode refs=reviewed.path("assetRefs");
        if(!refs.isArray()||refs.isEmpty()||refs.size()>9)throw unknown();
        var rendered=jdbc.query("""
            SELECT image_uuid,image_version,source_hash,rendered_hash,LOWER(SHA2(png_bytes,256))
            FROM marketing_reviewed_image_artifact WHERE content_id=? AND draft_revision=2 LIMIT 10
            """,(r,n)->new Render(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5)),content);
        if(rendered.size()!=refs.size())throw unknown();
        var selected=new ArrayList<Choice>();
        var hashes=new ArrayList<String>();
        var seen=new HashSet<String>();
        for(var ref:refs){
            var v=ref.path("version");var id=ref.path("assetId").textValue();var hash=ref.path("contentHash").textValue();
            if(!v.isIntegralNumber()||!v.canConvertToLong()||!seen.add(id))throw unknown();
            var choice=new Choice(content,1,id,v.longValue(),hash);
            var exact=rendered.stream().filter(r->r.image().equals(id)&&r.version()==choice.imageVersion()
                    &&r.sourceHash().equals(hash)&&hash64(r.renderedHash())&&r.renderedHash().equals(r.bytesHash())
                    &&!r.renderedHash().equals(hash)).toList();
            if(exact.size()!=1)throw unknown();
            selected.add(choice);
            hashes.add(exact.get(0).renderedHash());
        }
        var mapper=new ObjectMapper();
        // 物理选择表无顺序；原送审和冻结 PNG 摘要按原审批有序清单核对。
        var expected=CampaignHash.sha256(CampaignHash.canonicalJson(
                Map.of("assets",mapper.convertValue(refs,Object.class),"renderedHashes",hashes),mapper));
        if(!expected.equals(reviewed.path("assetHash").textValue()))throw unknown();
        return List.copyOf(selected);
    }

    static void requireExact(JdbcTemplate jdbc,long actor,List<Choice> expected){requireExact(jdbc,actor,expected,false);}
    static void requireExactPage(JdbcTemplate jdbc,long actor,List<Choice> expected){requireExact(jdbc,actor,expected,true);}
    private static void requireExact(JdbcTemplate jdbc,long actor,List<Choice> expected,boolean selectedOnly){
        var set=new HashSet<>(expected);
        if(actor<1||expected.isEmpty()||set.size()!=expected.size())throw unknown();
        var ids=expected.stream().map(Choice::content).distinct().toList();
        var params=new ArrayList<Object>();if(!selectedOnly)params.add(actor);params.addAll(ids);
        var slots=String.join(",",Collections.nCopies(ids.size(),"?"));
        var predicate=(selectedOnly?"":"selected_by=? OR ")+"draft_content_id IN ("+slots+")";
        // 既核原人的全部物理选择，也核涉案稿中任何错误选人；其他人无关稿不进本案。
        var actual=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by
            FROM marketing_draft_image_selection WHERE %s
            ORDER BY draft_content_id,draft_revision_no,image_uuid /* HR_PAGE */
            """.formatted(predicate),(r,n)->new Physical(new Choice(r.getString(1),r.getLong(2),r.getString(3),r.getLong(4),r.getString(5)),
                    r.getLong(6)),params.toArray());
        if(actual.size()!=expected.size()||actual.stream().anyMatch(r->r.actor()!=actor||!set.remove(r.choice()))||!set.isEmpty())throw unknown();
        // 该最小分支只绑定既有图库原图选择；不能把衍生选用行混进来或默认为空。
        var other=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM marketing_draft_derivative_selection WHERE "+predicate+")",Boolean.class,params.toArray());
        if(!Objects.equals(Boolean.FALSE,other))throw unknown();
    }

    private static boolean uuid(String s){
        try{return s!=null&&UUID.fromString(s).toString().equals(s);}
        catch(IllegalArgumentException malformed){return false;}
    }
    private static boolean hash64(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
