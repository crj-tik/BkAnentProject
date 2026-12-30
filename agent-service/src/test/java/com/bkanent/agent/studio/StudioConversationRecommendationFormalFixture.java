package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.FileSystemResource;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 用原 Customer 签名 SDK、实际需求/楼盘源及真 Listing 报告装配 V3 层，不复制生成路径。 */
public final class StudioConversationRecommendationFormalFixture {
    public static void compare(JdbcTemplate jdbc,StudioRepository repository,StudioArtifactsService artifacts,StudioCommandService commands,
            StudioRecommendationSourceReader source,ObjectMapper mapper,String owner,String work,String run,String session,JsonNode command)throws Exception{
        var root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath();
        if(!Files.isDirectory(root.resolve("sql/migrations")))root=Path.of("..").toAbsolutePath();
        new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/20261230_studio_v3_conversations.sql")))
                .execute(jdbc.getDataSource());
        var json=new StudioJson(mapper);var svc=new StudioConversationRecommendationService(repository,json,artifacts,commands,source);
        String cid="legacy:"+work;
        // 原开发中的有效 Work/Run 迁移为一对一历史会话；不生成额外的推荐或复制领域报告事实。
        svc.register(owner,cid,Map.of("intent","NEW_WORK","workId",work,"runId",run),StudioConversationRecommendationService.COMPARE);
        JsonNode ref=command.at("/artifactRefs/0");String series=ref.path("seriesId").asText(),revision=ref.path("revisionId").asText();
        var detail=mapper.valueToTree(svc.detail(owner,cid,work,run,series,ref.path("version").longValue(),revision));
        assertEquals(run,detail.at("/content/customerMatchSource/runId").asText());
        assertEquals(session,detail.at("/content/customerMatchSource/sessionId").asText());
        assertFalse(detail.path("content").has("criteria"));
        var page=mapper.valueToTree(svc.candidates(owner,cid,work,run,series,ref.path("version").longValue(),revision,null));
        assertEquals(detail.at("/content/criteriaHash"),page.path("criteriaHash"));
        assertEquals(2,page.path("items").size());
        assertTrue(svc.read(owner,new StudioConversationEvents.Run(work,run,session)).isEmpty());
        var body=Map.<String,Object>of("requestId",command.path("requestId").asText(),"expectedContextRevision",command.path("expectedContextRevision").longValue(),
                "revisionId",revision,"selection",mapper.convertValue(command.at("/input/selection"),List.class));
        var receipt=svc.compare(owner,cid,work,run,series,ref.path("version").longValue(),body);
        assertEquals("COMPLETED",receipt.get("status"));
        assertEquals(receipt,svc.receipt(owner,cid,work,run,command.path("requestId").asText()));
        var reportRef=json.objects(receipt.get("artifactRefs")).get(0);
        var saved=mapper.valueToTree(svc.detail(owner,cid,work,run,json.text(reportRef.get("seriesId")),json.number(reportRef.get("version")),json.text(reportRef.get("revisionId"))));
        assertEquals(command.at("/input/selection"),saved.at("/content/selection"));
        assertEquals(detail.at("/content/recommendationRef"),saved.at("/content/recommendationRef"));
        var goals=svc.read(owner,new StudioConversationEvents.Run(work,run,session));
        assertEquals(1,goals.size());assertEquals(2,goals.get(0).outcomes().size());
        assertEquals(reportRef.get("seriesId"),goals.get(0).outcomes().get(0).receiptRef().id());
        // 再走原 V1 命令的同原 key，后续原大组合直接核对领域报告仍唯一。
        System.out.println("STUDIO_V3_FORMAL_RECOMMENDATION_REAL_CUSTOMER_LISTING_PAIR_SCOPE_AND_ORIGINAL_RECEIPT_OK");
    }
}
