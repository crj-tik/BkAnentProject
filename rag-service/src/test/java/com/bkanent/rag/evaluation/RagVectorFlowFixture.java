package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagIndexEvent;
import com.bkanent.common.rag.RagSearchRequest;
import com.bkanent.rag.index.IndexDocument;
import com.bkanent.rag.storage.ProjectionCodec;
import com.bkanent.rag.storage.SpringAiMilvusDocumentStore;
import com.google.protobuf.ByteString;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.*;
import io.milvus.param.R;
import io.milvus.param.dml.SearchParam;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 仅替换模型 HTTP 响应和 Milvus SDK 的远端结果，验证真实客户端之间的向量和投影传递。 */
final class RagVectorFlowFixture {
    private final MilvusServiceClient client = mock(MilvusServiceClient.class);
    private final SpringAiMilvusDocumentStore store;
    private final MockRestServiceServer http;
    private final String documentId;
    private final int calls;

    RagVectorFlowFixture(RagReplayFixture fixture, Listing[] homes, RagSearchRequest query,
                         List<String> inputs, List<Integer> limits) throws IOException {
        assertEquals(inputs.size(), limits.size());
        calls = inputs.size() * 2;
        var space = fixture.require(SPACE);
        var schema = space.vectorSchema();
        var builder = RestClient.builder();
        http = MockRestServiceServer.bindTo(builder).build();
        float[] embedding = new float[schema.dimension()];
        embedding[embedding.length - 1] = -0.5f;
        // 两种授权依序运行。每次返回不同的首维，检测分支之间误用同一向量。
        for (int i = 0; i < calls; i++) {
            String input = inputs.get(i % inputs.size());
            embedding[0] = (i + 1) / 16f;
            var response = Map.of("object", "list", "model", schema.modelVersion(), "data",
                    List.of(Map.of("index", 0, "object", "embedding", "embedding", embedding)));
            http.expect(once(), requestTo("https://api.siliconflow.cn/v1/embeddings")).andExpect(request -> {
                var payload = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                assertEquals(schema.modelVersion(), payload.required("model").asText());
                assertEquals(List.of(input), JSON.convertValue(payload.required("input"), List.class));
            }).andRespond(withSuccess(JSON.writeValueAsBytes(response), MediaType.APPLICATION_JSON));
        }
        var api = OpenAiApi.builder().baseUrl("https://api.siliconflow.cn")
                .apiKey(UUID.randomUUID().toString()).restClientBuilder(builder).build();
        var model = new OpenAiEmbeddingModel(api, MetadataMode.NONE, OpenAiEmbeddingOptions.builder()
                .model(schema.modelVersion()).encodingFormat("float").build());
        store = spy(new SpringAiMilvusDocumentStore(fixture, client, model));
        // 本地没有集合，跳过结构探测，查询仍走生产 Spring AI 与 MilvusVectorStore。
        doNothing().when(store).verifySchema(any());
        var home = Arrays.stream(homes).filter(h -> h.state().equals("VISIBLE"))
                .filter(h -> RagDatasetAudit.matches(h.history().get(0).document(), query.filters()))
                .filter(h -> query.query().contains(h.history().get(0).document().attributes()
                        .get("title").scalar().split("·")[0])).findFirst().orElseThrow();
        documentId = home.documentId();
        var doc = home.history().get(0);
        var event = new RagIndexEvent(1, doc.eventId(), doc.eventId(), SPACE, documentId, doc.revision(),
                space.schemaVersion(), doc.operation(), doc.contentHash(), doc.document(), Instant.parse(doc.createdAt()));
        var metadata = ProjectionCodec.metadata(new IndexDocument(event, ""), space);
        var id = ProjectionCodec.physicalId(documentId);
        var result = SearchResultData.newBuilder().setNumQueries(1).setTopK(1).addTopks(1).addScores(.75f)
                .setIds(IDs.newBuilder().setStrId(StringArray.newBuilder().addData(id)))
                .addFieldsData(text(schema.idField(), id))
                .addFieldsData(text(schema.contentField(), doc.document().content()))
                .addFieldsData(FieldData.newBuilder().setFieldName(schema.metadataField()).setType(DataType.JSON)
                        .setScalars(ScalarField.newBuilder().setJsonData(JSONArray.newBuilder()
                                .addData(ByteString.copyFrom(JSON.writeValueAsBytes(metadata))))));
        var callsMade = new AtomicInteger();
        when(client.search(any(SearchParam.class))).thenAnswer(call -> {
            int index = callsMade.getAndIncrement();
            SearchParam param = call.getArgument(0);
            assertEquals(schema.collection(), param.getCollectionName());
            assertEquals(limits.get(index % limits.size()), param.getTopK());
            assertTrue(param.getExpr().contains("active"));
            for (var filter : query.filters()) assertTrue(param.getExpr().contains(filter.field()));
            assertEquals(1, param.getVectors().size());
            var values = (List<?>) param.getVectors().get(0);
            assertEquals(embedding.length, values.size());
            assertEquals((index + 1) / 16f, values.get(0));
            for (int i = 1; i < embedding.length; i++) assertEquals(embedding[i], values.get(i));
            return R.success(SearchResults.newBuilder().setStatus(Status.getDefaultInstance()).setResults(result).build());
        });
    }

    private static FieldData text(String field, String value) {
        return FieldData.newBuilder().setFieldName(field).setType(DataType.VarChar).setScalars(
                ScalarField.newBuilder().setStringData(StringArray.newBuilder().addData(value))).build();
    }

    SpringAiMilvusDocumentStore store() { return store; }
    String documentId() { return documentId; }

    void verify() {
        http.verify();
        org.mockito.Mockito.verify(client, times(calls)).search(any(SearchParam.class));
    }
}
