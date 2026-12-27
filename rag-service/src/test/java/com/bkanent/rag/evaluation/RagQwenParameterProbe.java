package com.bkanent.rag.evaluation;

import com.bkanent.rag.security.http.RagEndpointPolicy;
import com.bkanent.rag.security.http.RagHttpDeadline;
import com.bkanent.rag.security.http.RagHttpTransportConfiguration;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.digest;

/** 千问单题参数对照。仅显式运行 main 时允许派发，完整回放使用独立账本并保留首次漂移即停。 */
public final class RagQwenParameterProbe {
    private static final String HOST = "cn-beijing.maas.qianwenaiapi.com";
    private static final URI URI_EMBED = URI.create("https://" + HOST + "/compatible-mode/v1/embeddings");
    private static final String MODEL = "qwen3.7-text-embedding";
    private static final String CONTROL = "c5cb10e8687e973f403f4271aeea55daff7e639e0663187619f33bf85bf0eafb";
    private static final String DEV = "56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277";
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    enum Group {
        A(1024, "float"), B(1024, "base64"), C(2560, "base64");

        final int dimension;
        final String format;

        Group(int dimension, String format) {
            this.dimension = dimension;
            this.format = format;
        }
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("千问对照检查失败");
    }

    static Map<Group, byte[]> requests(Path dir) throws Exception {
        RagDataset.main(new String[]{dir.toString(), "dev"});
        new RagDatasetAudit().audit(dir, "dev");
        require(DEV.equals(digest(dir.resolve("dev/manifest.json"))));
        var question = JSON.readTree(dir.resolve("dev/queries.json").toFile()).required(76).required("request");
        require("dev-unclear-12".equals(question.path("requestId").textValue()));
        var requests = new EnumMap<Group, byte[]>(Group.class);
        for (Group group : Group.values()) {
            var body = new LinkedHashMap<String, Object>();
            body.put("model", MODEL);
            body.put("input", List.of(question.required("query").textValue()));
            body.put("encoding_format", group.format);
            body.put("dimensions", group.dimension);
            requests.put(group, JSON.writeValueAsBytes(body));
        }
        require(CONTROL.equals(digest(requests.get(Group.A))));
        return requests;
    }

    static float[] decode(JsonNode values, int dim) {
        float[] vector = new float[dim];
        if (values.isTextual()) {
            var raw = Base64.getDecoder().decode(values.textValue());
            require(raw.length == dim * Float.BYTES);
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vector);
        } else {
            require(values.isArray() && values.size() == dim);
            for (int i = 0; i < dim; i++) {
                require(values.get(i).isNumber());
                vector[i] = values.get(i).floatValue();
            }
        }
        double squared = 0;
        for (float v : vector) {
            require(Float.isFinite(v));
            squared += (double) v * v;
        }
        require(Math.abs(Math.sqrt(squared) - 1) <= 1e-3);
        return vector;
    }

    static String fingerprint(float[] vector) {
        var data = ByteBuffer.allocate(vector.length * Float.BYTES);
        for (float value : vector) data.putFloat(value);
        return digest(data.array());
    }

    private static void log(Path file, Map<String, Object> fields) throws Exception {
        Files.writeString(file, JSON.writeValueAsString(fields) + "\n", StandardOpenOption.APPEND, StandardOpenOption.SYNC);
    }

    static List<Group> order() {
        List<Group> groups = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            for (int j = 0; j < 3; j++) groups.add(Group.values()[(i + j) % 3]);
        }
        return List.copyOf(groups);
    }

    public static void main(String[] args) {
        try {
            require(args.length == 4 && "T05-DEV-3x20".equals(args[0]));
            var end = Instant.ofEpochSecond(Long.parseLong(args[3]));
            require(end.isAfter(Instant.now()) && !end.isAfter(Instant.now().plusSeconds(7200)));
            var requests = requests(Path.of(args[1]));
            var file = Files.createFile(Path.of(args[2]));
            var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String key = input.readLine();
            require(key != null && key.matches("[!-~]{1,4096}") && input.readLine() == null);
            try (var ctx = new AnnotationConfigApplicationContext()) {
                ctx.setEnvironment(new MockEnvironment().withProperty("rag.http.mode", "PUBLIC_ONLY")
                        .withProperty("rag.http.allowed-hosts", HOST));
                ctx.register(RagHttpTransportConfiguration.class);
                ctx.refresh();
                ctx.getBean(RagEndpointPolicy.class).validateUrl(URI_EMBED.toString());
                RestClient http = ctx.getBean("ragProtectedRestClientBuilder", RestClient.Builder.class).build();
                var first = new EnumMap<Group, float[]>(Group.class);
                var seen = new HashSet<String>();
                int n = 0;
                for (Group group : order()) {
                    if (n != 0) Thread.sleep(1500);
                    require(++n <= 60 && Instant.now().plusSeconds(5).isBefore(end));
                    String id = UUID.randomUUID().toString();
                    byte[] body = requests.get(group);
                    // 先同步记录派发，失败不补发。只比较固定六十次中的样本，不能补齐后择优。
                    log(file, Map.of("phase", "REQUEST", "at", Instant.now().toString(), "call", n, "group", group,
                            "id", id, "requestSha256", digest(body), "dimension", group.dimension, "format", group.format));
                    int call = n;
                    byte[] bytes;
                    try (var ignored = RagHttpDeadline.open(Duration.ofSeconds(5))) {
                        bytes = http.post().uri(URI_EMBED).contentType(MediaType.APPLICATION_JSON)
                                .headers(h -> { h.setBearerAuth(key); h.set("X-Request-ID", id); })
                                .body(body).exchange((sent, reply) -> {
                                    int status = reply.getStatusCode().value();
                                    String upstream = reply.getHeaders().getFirst("X-Request-ID");
                                    try {
                                        log(file, Map.of("phase", "HTTP", "call", call, "id", id, "status", status,
                                                "upstreamSha256", upstream == null ? "-" : digest(upstream.getBytes(StandardCharsets.UTF_8))));
                                    } catch (Exception io) {
                                        throw new IllegalStateException();
                                    }
                                    require(status == 200);
                                    return reply.getBody().readNBytes(1024 * 1024);
                                });
                    }
                    require(bytes != null && bytes.length < 1024 * 1024);
                    var result = JSON.readTree(bytes);
                    String upstream = result.required("id").textValue();
                    require(upstream != null && !upstream.isBlank() && seen.add(upstream) && !result.hasNonNull("error")
                            && MODEL.equals(result.path("model").textValue()));
                    var data = result.required("data");
                    require(data.isArray() && data.size() == 1 && data.get(0).path("index").isIntegralNumber()
                            && data.get(0).get("index").canConvertToInt() && data.get(0).get("index").intValue() == 0);
                    var values = data.get(0).required("embedding");
                    var vector = decode(values, group.dimension);
                    var reference = first.computeIfAbsent(group, k -> vector);
                    var output = new LinkedHashMap<String, Object>();
                    output.put("phase", "OUTPUT");
                    output.put("call", n);
                    output.put("id", id);
                    output.put("responseIdSha256", digest(upstream.getBytes(StandardCharsets.UTF_8)));
                    output.put("responseSha256", digest(bytes));
                    output.put("format", values.isArray() ? "float" : "base64");
                    output.put("vectorSha256", fingerprint(vector));
                    int changed = 0;
                    double max = 0;
                    for (int i = 0; i < vector.length; i++) {
                        if (Float.compare(reference[i], vector[i]) != 0) changed++;
                        max = Math.max(max, Math.abs((double) reference[i] - vector[i]));
                    }
                    output.put("changedComponents", changed);
                    output.put("maxAbsDelta", max);
                    if (values.isTextual()) {
                        output.put("rawSha256", digest(Base64.getDecoder().decode(values.textValue())));
                    } else if (group.dimension == 1024) {
                        var check = new RagDevEmbeddingEvidence().inspect(n, "EMBED_QUERY", digest(body), bytes);
                        require(check.referenceSha256().equals(fingerprint(vector)));
                        output.put("decimalSha256", check.decimalSha256());
                    }
                    log(file, output);
                }
                System.out.println("T05 PARAMETERS recorded=" + n);
            }
        } catch (Exception failure) {
            System.out.println("T05 PARAMETERS stopped " + failure.getClass().getSimpleName()
                    + " at " + failure.getStackTrace()[0]);
            System.exit(1);
        }
    }
}
