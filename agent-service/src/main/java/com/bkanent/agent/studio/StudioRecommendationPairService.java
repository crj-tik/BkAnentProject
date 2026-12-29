package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.common.a2a.workflow.*;
import com.bkanent.common.listing.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;

/** 新推荐工件专用的显式两套选择；旧2–6命令仍由原入口处理。 */
@Service
public final class StudioRecommendationPairService {
    public static final String ACTION="listing.comparison.create-pair",PREFIX="compare-pair:";
    private final StudioRepository repository;
    private final StudioJson studio;
    private final StudioArtifactsService artifacts;
    private final StudioWorkspaceService works;
    private final StudioRecommendationSourceReader reader;
    private final AgentExecutionBindingCoordinator binder;
    private final SupervisedWorkflowTransport transport;
    private final ObjectMapper json;
    private final WorkflowContractRegistry contracts=new WorkflowContractRegistry();
    public StudioRecommendationPairService(StudioRepository repository,StudioJson studio,StudioArtifactsService artifacts,
            StudioWorkspaceService works,StudioRecommendationSourceReader reader,AgentExecutionBindingCoordinator binder,
            SupervisedWorkflowTransport transport,ObjectMapper json){
        this.repository=repository;this.studio=studio;this.artifacts=artifacts;this.works=works;this.reader=reader;
        this.binder=binder;this.transport=transport;this.json=json;
    }
    private record Anchor(String work,String run,String session,String series,String revision,long version,long context,JsonNode content,
                          StudioRecommendationSourceReader.Criteria criteria){}
    private Anchor anchor(String owner,String series,long version,String expectedWork,String expectedRevision){
        var meta=artifacts.series(owner,series,false);
        if(!"listing.recommendation".equals(meta.get("artifact_type"))||meta.get("source_artifact_id")==null)throw StudioException.missing();
        String work=studio.text(meta.get("work_id"));var current=repository.work(owner,work,false);
        if(expectedWork!=null&&!expectedWork.equals(work))throw StudioException.missing();
        if(version!=studio.number(meta.get("current_version")))throw StudioRecommendationSourceReader.changed();
        var rows=repository.queryForList("SELECT * FROM studio_artifact_revision WHERE series_id=? AND version_no=?",series,version);
        if(rows.size()!=1)throw StudioException.missing();var row=rows.get(0);
        long context=studio.number(row.get("context_revision"));String revision=studio.text(row.get("revision_id"));
        if(context!=studio.number(current.get("context_revision"))||expectedRevision!=null&&!revision.equals(expectedRevision))
            throw StudioRecommendationSourceReader.changed();
        String run=studio.text(row.get("task_id")),session=studio.text(current.get("session_id"));
        if(run.isBlank()||session.isBlank()||!"AGENT".equals(row.get("origin")))throw StudioException.missing();
        // 只用原服务持久推荐的条件/精确买方指针，不接受客户端提供条件或报告身份。
        var content=json.valueToTree(studio.read(studio.text(row.get("content_json"))));
        if(!Set.of("READY","NO_CANDIDATES").contains(content.path("outcome").asText())
                ||!content.at("/recommendationRef/artifactId").asText().matches("rec-[a-f0-9-]{36}")
                ||content.at("/recommendationRef/version").asLong()!=1)throw StudioRecommendationSourceReader.changed();
        var criteria=reader.criteria(owner,content,run,session);
        return new Anchor(work,run,session,series,revision,version,context,content,criteria);
    }
    public Map<String,Object> candidates(String owner,String series,long version,String cursor){
        var base=anchor(owner,series,version,null,null);
        int regionIndex=0;String next=null;var regions=base.criteria().value().path("regionRefs");
        if(cursor!=null){
            if(cursor.length()>1200)throw StudioException.invalid("同条件候选游标无效");
            try{
                var parts=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split(":",3);
                if(parts.length!=3||!base.criteria().hash().equals(parts[0]))throw new IllegalArgumentException();
                regionIndex=Integer.parseInt(parts[1]);next=parts[2].isEmpty()?null:parts[2];
                if(regionIndex<0||regionIndex>=regions.size()||next!=null&&next.length()>512)throw new IllegalArgumentException();
            }catch(RuntimeException invalid){throw StudioException.invalid("同条件候选游标无效");}
        }
        String region=regions.get(regionIndex).textValue();
        var page=reader.page(owner,base.criteria(),region,next);
        List<JsonNode> items=new ArrayList<>();Set<ListingRef> seen=new HashSet<>();
        for(var item:page.items()){
            if(item.status()!=ListingSourceStatus.CURRENT||item.snapshot()==null||!item.listingRef().equals(item.snapshot().listingRef())
                    ||!seen.add(item.listingRef()))throw StudioException.unavailable("房源筛选响应不完整");
            MatchingCandidateProjection.requireHard(item.snapshot(),region,base.criteria().value());
            items.add(MatchingCandidateProjection.rankedItem(json,item.snapshot(),base.criteria().value()));
        }
        String following=page.nextCursor();
        if(following==null)regionIndex++;
        else if(following.equals(next))throw StudioException.unavailable("房源筛选游标未前进");
        String token=regionIndex>=regions.size()?null:Base64.getUrlEncoder().withoutPadding().encodeToString(
            (base.criteria().hash()+":"+regionIndex+":"+(following==null?"":following)).getBytes(StandardCharsets.UTF_8));
        // 返回当前原事实的逐条候选及来源版本；不限于推荐的十套，不另生成推荐工件。
        var latest=anchor(owner,series,version,base.work(),base.revision());
        if(!base.criteria().equals(latest.criteria()))throw StudioRecommendationSourceReader.changed();
        var result=new LinkedHashMap<String,Object>();
        result.put("recommendationRef",base.content().get("recommendationRef"));result.put("criteriaHash",base.criteria().hash());
        result.put("items",items);result.put("nextCursor",token);return result;
    }
    Map<String,Object> execute(String owner,String work,String action,String requestId,String hash,Map<String,Object> body){
        if(!Set.of("actionId","requestId","expectedContextRevision","artifactRefs","input").equals(body.keySet()))
            throw StudioException.invalid("两套选择请求格式无效");
        String series=action.substring(PREFIX.length());var refs=studio.objects(body.get("artifactRefs"));
        if(refs.size()!=1||!(body.get("artifactRefs") instanceof List<?> raw)||raw.size()!=1
                ||!series.equals(refs.get(0).get("seriesId")))throw StudioException.invalid("请选择对应的本次推荐成果");
        var ref=refs.get(0);if(!Set.of("seriesId","revisionId","version").equals(ref.keySet()))throw StudioException.invalid("推荐工件版本格式无效");
        long version=studio.number(ref.get("version"));
        var base=anchor(owner,series,version,work,studio.required(ref.get("revisionId"),"推荐修订编号",128));
        if(studio.number(body.get("expectedContextRevision"))!=base.context())throw StudioRecommendationSourceReader.changed();
        var input=studio.object(body.get("input"));
        if(!Set.of("selection").equals(input.keySet())||!(input.get("selection") instanceof List<?> selected)||selected.size()!=2)
            throw StudioException.invalid("请选择两套不同的房源");
        var payload=json.createObjectNode();payload.set("criteria",base.criteria().value());
        payload.set("recommendationRef",base.content().get("recommendationRef"));payload.set("selection",json.valueToTree(selected));
        if(base.criteria().customerId()!=null)payload.put("customerId",base.criteria().customerId()).put("projectKey",base.criteria().projectKey());
        String id=UUID.nameUUIDFromBytes((owner+":"+work+":"+requestId+":comparison-pair").getBytes(StandardCharsets.UTF_8)).toString();
        var envelope=json.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST").put("messageId",id)
            .put("workflowId",base.run()).put("sourceAgent","supervisor").put("targetAgent","listing-agent")
            .put("action",ACTION).put("contractVersion","1.0").put("sentAt",Instant.now().toString()).put("idempotencyKey",id);
        envelope.set("payload",payload);
        try{contracts.validateRequest("listing-agent",ACTION,"1.0",envelope);}
        catch(IllegalArgumentException invalid){throw StudioException.invalid("请选择两套不同房源及其原来源版本");}
        if(!transport.recommendationConfigured())throw StudioException.unavailable("实际房源对比服务暂不可用");
        binder.bindRecommendationPair(owner,work,base.run(),base.session(),requestId,payload);
        var response=transport.exchangeListingComparisonPair(UUID.randomUUID().toString(),base.session(),envelope);
        contracts.validateResponse("listing-agent",ACTION,"1.0",envelope,response);
        if(!"SUCCEEDED".equals(response.path("status").asText())){
            String code=response.at("/payload/code").asText();
            switch(code){
                case "SOURCE_VERSION_CONFLICT","CONTEXT_CONFLICT" -> throw StudioRecommendationSourceReader.changed();
                case "FORBIDDEN","PERMISSION_DENIED","NOT_FOUND" -> throw new StudioException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "SOURCE_NOT_ACCESSIBLE","所选房源已不在售、超出本次硬条件或当前无权使用，请重新选择");
                case "INVALID_ARGUMENT" -> throw StudioException.invalid("请选择两套不同且符合条件的房源");
                default -> throw StudioException.unavailable("实际对比未完成，请保留本次选择后重试");
            }
        }
        var report=response.at("/payload/report");
        if(!base.criteria().hash().equals(report.path("criteriaHash").textValue())
                ||!base.content().path("recommendationRef").equals(report.path("recommendationRef")))
            throw StudioRecommendationSourceReader.changed();
        // 报告事实只来自已验证领域响应。框架工件不重复保存正式买方的私有条件。
        var view=(com.fasterxml.jackson.databind.node.ObjectNode)report.deepCopy();view.remove(List.of("criteria","pdfDownloadPath"));
        var content=projection(view,base,selected);
        var sourceRefs=new ArrayList<Map<String,Object>>();
        for(var card:view.path("cards"))sourceRefs.add(Map.of("type","recommendation-listing","id",card.at("/listingRef/sourceId").asText(),
            "sourceSystem",card.at("/listingRef/sourceSystem").asText(),"sourceRevision",card.path("revision").asText()));
        var latest=anchor(owner,series,version,work,base.revision());
        if(!base.criteria().equals(latest.criteria()))throw StudioRecommendationSourceReader.changed();
        var created=artifacts.create(owner,work,base.run(),null,"listing.comparison","两套房源对比",content,List.copyOf(sourceRefs),base.context(),"COMMAND");
        works.recordReceipt(owner,work,requestId,hash,"CREATE_COMPARISON_PAIR","COMPLETED",Map.of("artifactRefs",List.of(created)));
        return works.receipt(owner,work,requestId,hash);
    }
    private Map<String,Object> projection(JsonNode report,Anchor base,List<?> selection){
        Map<String,Object> content=new LinkedHashMap<>();
        content.put("comparisonMode","PAIR");content.put("reportId",report.path("reportId").asText());
        content.put("rulesVersion",report.path("rulesVersion").asText());content.put("createdAt",report.path("createdAt").asText());
        content.put("criteriaHash",base.criteria().hash());content.put("recommendationRef",report.get("recommendationRef"));
        content.put("selection",selection);content.put("report",report);
        content.put("baseArtifactRef",Map.of("seriesId",base.series(),"revisionId",base.revision(),"version",base.version()));
        List<Map<String,Object>> columns=new ArrayList<>(),snapshots=new ArrayList<>(),rows=new ArrayList<>();
        // 工作台仅调整显示排列，不再根据卡片文本独立生成一套表格；源域返回原报告行。
        var domainRows=report.path("rows");var cards=report.path("cards");var selected=json.valueToTree(selection);
        if(!domainRows.isArray()||domainRows.size()!=2||cards.size()!=2)
            throw StudioException.unavailable("实际领域报告缺少原表格");
        for(int i=0;i<cards.size();i++){
            var card=cards.get(i);var row=domainRows.get(i);var choice=selected.get(i);
            if(!card.path("listingRef").equals(row.path("listingRef"))
                    ||!choice.path("listingRef").equals(card.path("listingRef"))
                    ||!choice.path("expectedRevision").equals(card.path("revision")))
                throw StudioException.unavailable("实际领域报告与原选择不一致");
            String source=card.at("/listingRef/sourceSystem").asText(),id=card.at("/listingRef/sourceId").asText(),title=card.path("title").asText("房源");
            var identity=Map.of("sourceSystem",source,"sourceId",id,"sourceRevision",card.path("revision").asText(),"contentHash",card.path("contentHash").asText(),"dataMode","UNKNOWN");
            var column=new LinkedHashMap<String,Object>(identity);
            column.put("listingId",id);column.put("sourceKey",source+":"+id);column.put("title",title);columns.add(column);
            var snapshot=new LinkedHashMap<String,Object>();snapshot.put("id",id);snapshot.put("title",title);
            snapshot.put("totalPrice",card.get("totalPrice"));snapshot.put("areaSqm",card.get("areaSquareMetres"));
            snapshot.put("layout",card.at("/attributes/layout").asText(null));snapshot.put("status",card.at("/attributes/status").asText(null));
            snapshot.put("sourceRef",identity);snapshot.putAll(identity);snapshots.add(snapshot);
        }
        String[][] fields={{"totalPrice","总价（元）","totalPriceCny"},{"area","面积（㎡）","areaSquareMetres"},
            {"unitPrice","单价（元/㎡）","unitPriceCnyPerSquareMetre"},{"layout","户型","layout"},{"floor","楼层","floorLevel"},
            {"decoration","装修","decoration"},{"schoolZone","学区记录（需核实）","schoolZone"},{"traffic","交通","traffic"},
            {"verificationStatus","核验状态","verificationStatus"},{"status","房源状态","status"}};
        for(var field:fields){
            Map<String,String> values=new LinkedHashMap<>();
            for(var row:domainRows){
                String key=row.at("/listingRef/sourceSystem").asText()+":"+row.at("/listingRef/sourceId").asText();
                values.put(key,row.path("values").path(field[2]).textValue());
            }
            rows.add(Map.of("key",field[0],"label",field[1],"values",values));
        }
        content.put("columns",columns);content.put("rows",rows);content.put("snapshots",snapshots);
        content.put("generatedAt",report.path("createdAt").asText());content.put("dataMode","UNKNOWN");
        content.put("analysisMode","实际房源领域报告，未调用 AI 推断");
        return content;
    }
}
