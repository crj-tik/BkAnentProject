package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.index.IndexDocument;
import com.bkanent.rag.storage.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import io.milvus.client.MilvusServiceClient;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.grpc.*;
import io.milvus.param.R;
import io.milvus.param.dml.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import org.apache.http.HttpVersion;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.message.BasicStatusLine;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;

import static com.bkanent.rag.model.SelfHostedModelsTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ListingProjectionTest {
    private static final String ID = "listing:one";
    private static final String SPACE = "listing.knowledge";
    private static final String DIGEST = SelfHostedModels.vectorDigest(new float[]{.6f, .8f});
    private final SelfHostedModelsTest fixture = new SelfHostedModelsTest();
    private final ObjectMapper json = new ObjectMapper();
    private final RagSpaceDefinition space;
    private final MilvusServiceClient sdk = mock(MilvusServiceClient.class);
    private final ElasticsearchDeadlineReader reader = mock(ElasticsearchDeadlineReader.class);
    private final SpringAiMilvusDocumentStore vector;
    private final ElasticsearchProjectionStore keyword;
    private final IndexDocument document;
    private final Map<String, ListingProjection> page;
    private final Map<String, Object> metadata;

    ListingProjectionTest() throws IOException {
        var env = fixture.env;
        new YamlPropertySourceLoader().load("base", new FileSystemResource("../nacos/rag-service.yaml"))
                .forEach(env.getPropertySources()::addLast);
        space = fixture.plan.isolated(Binder.get(env).bind("rag", RagProperties.class).get()).spaces().get(SPACE);
        var registry = mock(RagSpaceRegistry.class);
        when(registry.require(SPACE)).thenReturn(space);
        when(registry.requireReady(SPACE)).thenReturn(space);
        when(sdk.withRetry(any(io.milvus.param.RetryParam.class))).thenReturn(sdk);
        when(sdk.withTimeout(anyLong(), any())).thenReturn(sdk);
        vector = spy(new SpringAiMilvusDocumentStore(registry, sdk, fixture.models));
        doNothing().when(vector).verifySchema(any());
        keyword = new ElasticsearchProjectionStore(registry, null, json, reader);
        var doc = new RagDocument("listing", ID, "合成正文", Map.of("listingId", RagValue.string(ID),
                "active", RagValue.bool(true), "totalPrice", RagValue.number(500)));
        var op = RagIndexOperation.UPSERT;
        document = new IndexDocument(new RagIndexEvent(1, "req", "evt", SPACE, ID, 7L, "1", op,
                RagCanonicalHash.documentHash(op, doc), doc, Instant.EPOCH), "");
        page = Map.of(ID, new ListingProjection(document, DIGEST));
        metadata = ProjectionCodec.metadata(document, space);
    }

    @Test void realSpringAiWriteAndStrongReadHaveIdenticalFloatDigest() throws IOException {
        when(sdk.delete(any(DeleteParam.class))).thenReturn(R.success(MutationResult.newBuilder().setDeleteCnt(1).build()));
        when(sdk.insert(any(InsertParam.class))).thenReturn(R.success(MutationResult.newBuilder().setInsertCnt(1).build()));
        fixture.http.expect(requestTo(EMBED)).andRespond(withSuccess("""
                {"model":"listing-embedding-v1","data":[{"index":0,"embedding":[0.6,0.8]}]}
                """, MediaType.APPLICATION_JSON));
        assertThat(vector.upsertWithDigest(document)).isEqualTo(DIGEST);
        fixture.http.verify();
        verify(sdk).insert(any(InsertParam.class));
        when(sdk.query(any(QueryParam.class))).thenReturn(R.success(result(ID, "合成正文", .6f, .8f)));
        assertThat(vector.inspect(SPACE, ID).orElseThrow().vectorDigest()).isEqualTo(DIGEST);
        vector.verifyListingPage(space, page);
        verify(sdk, times(2)).query(argThat((QueryParam q) ->
                q.getConsistencyLevel() == ConsistencyLevelEnum.STRONG
                        && q.getDatabaseName().equals(space.vectorSchema().database())
                        && q.getCollectionName().equals(space.vectorSchema().collection())
                        && q.getExpr().contains(ProjectionCodec.physicalId(ID)) && !q.getExpr().contains(ID)));
    }

    @Test void exactTotalsAndVerifiedKeywordPage() throws IOException {
        when(sdk.query(any(QueryParam.class))).thenReturn(R.success(QueryResults.newBuilder()
                .addFieldsData(FieldData.newBuilder().setType(DataType.Int64).setFieldName("count(*)")
                        .setScalars(ScalarField.newBuilder().setLongData(LongArray.newBuilder().addData(1)))).build()));
        assertThat(vector.listingCount(space)).isOne();
        verify(sdk).query(argThat((QueryParam q) -> q.getOutFields().equals(List.of("count(*)"))
                && q.getConsistencyLevel() == ConsistencyLevelEnum.STRONG));
        doReturn(es("ok"), es("ok")).when(reader).read(any(), any(), anyInt());
        assertThat(keyword.listingCount(space)).isOne();
        keyword.verifyListingPage(space, page);
        verify(reader, times(2)).read(argThat((Request q) ->
                q.getEndpoint().equals("/" + space.elasticsearchIndex() + "/_search")), any(), anyInt());
    }

    @ParameterizedTest @ValueSource(strings = {"content", "filter", "hash", "schema", "id", "physical", "missing",
            "timeout", "partial", "skipped", "approximate", "duplicate", "deleted"})
    void rejectsMisleadingKeywordResults(String change) throws IOException {
        doReturn(es(change)).when(reader).read(any(), any(), anyInt());
        assertThatThrownBy(() -> keyword.verifyListingPage(space, change.equals("deleted") ? deleted() : page))
                .isInstanceOf(RagException.class);
    }

    @ParameterizedTest @ValueSource(strings = {"vector", "dimension", "nan", "content", "filter", "id", "missing", "deleted"})
    void rejectsNonmatchingMilvusEvenWithUnchangedHash(String change) throws IOException {
        if (change.equals("filter")) metadata.put("active", false);
        var response = switch (change) {
            case "vector" -> result(ID, "合成正文", .8f, .6f);
            case "dimension" -> result(ID, "合成正文", .6f);
            case "nan" -> result(ID, "合成正文", Float.NaN, .6f);
            case "content" -> result(ID, "变更正文", .6f, .8f);
            case "id" -> result("other", "合成正文", .6f, .8f);
            case "missing" -> QueryResults.getDefaultInstance();
            default -> result(ID, "合成正文", .6f, .8f);
        };
        when(sdk.query(any(QueryParam.class))).thenReturn(R.success(response));
        assertThatThrownBy(() -> vector.verifyListingPage(space, change.equals("deleted") ? deleted() : page))
                .isInstanceOf(RagException.class);
    }

    private Map<String, ListingProjection> deleted() {
        var op = RagIndexOperation.DELETE;
        var event = new RagIndexEvent(1, "req", "del", SPACE, ID, 8, "1", op,
                RagCanonicalHash.documentHash(op, null), null, Instant.EPOCH);
        return Map.of(ID, new ListingProjection(new IndexDocument(event, ""), null));
    }

    private Response es(String change) throws IOException {
        switch (change) {
            case "filter" -> metadata.put("active", false);
            case "hash" -> metadata.put("contentHash", "0".repeat(64));
            case "schema" -> metadata.put("schemaVersion", "other");
        }
        var source = Map.of("documentId", ID, "content", change.equals("content") ? "错误正文" : "合成正文", "metadata", metadata);
        var hit = Map.of("_id", change.equals("id") ? "other" : ID, "_source", source,
                "_index", change.equals("physical") ? "old" : space.elasticsearchIndex());
        var hits = switch (change) {
            case "missing" -> List.of();
            case "duplicate" -> List.of(hit, hit);
            default -> List.of(hit);
        };
        var result = Map.of("timed_out", change.equals("timeout"), "_shards", Map.of("failed", change.equals("partial") ? 1 : 0,
                        "total", 2, "successful", change.equals("skipped") ? 1 : 2),
                "hits", Map.of("hits", hits, "total", Map.of("relation", change.equals("approximate") ? "gte" : "eq", "value", hits.size())));
        Response response = mock(Response.class);
        when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, 200, "OK"));
        when(response.getEntity()).thenReturn(new ByteArrayEntity(json.writeValueAsBytes(result)));
        return response;
    }

    private QueryResults result(String id, String content, Float... values) throws IOException {
        var v = space.vectorSchema();
        return QueryResults.newBuilder()
                .addFieldsData(text(v.idField(), ProjectionCodec.physicalId(id)))
                .addFieldsData(text(v.contentField(), content))
                .addFieldsData(FieldData.newBuilder().setFieldName(v.metadataField()).setType(DataType.JSON)
                        .setScalars(ScalarField.newBuilder().setJsonData(JSONArray.newBuilder()
                                .addData(ByteString.copyFrom(json.writeValueAsBytes(metadata))))))
                .addFieldsData(FieldData.newBuilder().setFieldName(v.vectorField()).setType(DataType.FloatVector)
                        .setVectors(VectorField.newBuilder().setDim(values.length)
                                .setFloatVector(FloatArray.newBuilder().addAllData(Arrays.asList(values)))))
                .build();
    }

    private static FieldData text(String key, String value) {
        return FieldData.newBuilder().setFieldName(key).setType(DataType.VarChar).setScalars(
                ScalarField.newBuilder().setStringData(StringArray.newBuilder().addData(value))).build();
    }
}
