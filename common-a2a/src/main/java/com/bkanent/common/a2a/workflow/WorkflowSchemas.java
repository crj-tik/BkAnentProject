package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/** Closed Draft 2020-12 catalog. Locations passed to the compiler come exclusively from the registry. */
final class WorkflowSchemas {

    static final String ENVELOPE = "urn:bkanent:agent:supervised-workflow:1.0";
    static final String LISTING = "urn:bkanent:a2a:listing-actions:1.0";
    static final String MARKETING = "urn:bkanent:a2a:marketing-actions:1.0";
    static final String CUSTOMER = "urn:bkanent:a2a:customer-matching:1.0";
    static final String COMPARISON = "urn:bkanent:a2a:recommendation-comparison:1.0";
    static final String CUSTOMER_DEMAND = "urn:bkanent:a2a:customer-demand:1.0";
    private static final String DIALECT = "https://json-schema.org/draft/2020-12/schema";
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final SchemaValidatorsConfig CONFIG = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();

    private final Map<String, JsonNode> documents;
    private final JsonSchemaFactory factory;

    WorkflowSchemas(JsonNode envelope, JsonNode listing, JsonNode marketing) {
        this(envelope, listing, marketing, readResource("matching-actions.schema.json"));
    }

    WorkflowSchemas(JsonNode envelope, JsonNode listing, JsonNode marketing, JsonNode customer) {
        this(envelope, listing, marketing, customer, readResource("comparison-actions.schema.json"));
    }

    WorkflowSchemas(JsonNode envelope, JsonNode listing, JsonNode marketing, JsonNode customer, JsonNode comparison) {
        documents = Map.of(ENVELOPE, document(ENVELOPE, envelope), LISTING, document(LISTING, listing),
                MARKETING, document(MARKETING, marketing), CUSTOMER, document(CUSTOMER, customer),
                COMPARISON, document(COMPARISON, comparison),
                CUSTOMER_DEMAND, document(CUSTOMER_DEMAND, readResource("demand-actions.schema.json")));
        Map<String, String> sources = new HashMap<>();
        documents.forEach((id, node) -> {
            checkReferences(id, node, true);
            sources.put(id, node.toString());
        });
        // A map loader alone falls through to networknt's default URI/file loaders on a miss.
        factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012, builder -> builder
                .schemaLoaders(loaders -> loaders.schemas(sources).add(iri -> {
                    throw new IllegalArgumentException("Schema outside the built-in workflow catalog");
                })));
    }

    static JsonNode readResource(String fileName) {
        try (InputStream input = WorkflowSchemas.class.getResourceAsStream("/contracts/a2a-workflow/" + fileName)) {
            if (input == null) {
                throw new IllegalStateException("Missing packaged workflow contract: " + fileName);
            }
            return JSON.readTree(input);
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot read packaged workflow contract: " + fileName, ex);
        }
    }

    private static JsonNode document(String id, JsonNode node) {
        if (node == null || !id.equals(node.path("$id").textValue()) || !DIALECT.equals(node.path("$schema").textValue())) {
            throw new IllegalArgumentException("Unexpected workflow schema identity or dialect: " + id);
        }
        return node.deepCopy();
    }

    private void checkReferences(String id, JsonNode node, boolean root) {
        // The managed schemas use just document IDs and JSON Pointer $refs. Do not accept another
        // resolution base, dialect or dynamic reference that our fingerprint traversal does not model.
        if ((!root && (node.has("$id") || node.has("$schema"))) || node.has("$dynamicRef") || node.has("$recursiveRef")) {
            throw new IllegalArgumentException("Unsupported workflow schema reference scope");
        }
        if (node.has("$ref")) {
            at(resolve(id, node.get("$ref")));
        }
        node.forEach(child -> checkReferences(id, child, false));
    }

    private static String resolve(String id, JsonNode reference) {
        String ref = reference.textValue();
        if (ref == null || !ref.contains("#/") || ref.contains("%")) {
            throw new IllegalArgumentException("Workflow contracts require a local JSON Pointer reference");
        }
        return ref.startsWith("#") ? id + ref : ref;
    }

    JsonNode at(String location) {
        int hash = location.indexOf('#');
        JsonNode document = documents.get(hash < 0 ? location : location.substring(0, hash));
        if (document == null) {
            throw new IllegalArgumentException("Unknown workflow schema document");
        }
        JsonNode node = hash < 0 ? document : document.at(location.substring(hash + 1));
        if (node.isMissingNode()) {
            throw new IllegalArgumentException("Unresolved workflow schema pointer: " + location);
        }
        return node;
    }

    /** 合并本专项可达的共享定义；对外只保留本地引用，不要求模型或消费者到网络取 Schema。 */
    ObjectNode comparisonCatalog() {
        ObjectNode result = ((ObjectNode) at(COMPARISON)).deepCopy();
        result.put("$id", COMPARISON + ":bundled");
        var definitions = result.putObject("$defs");
        bindComparisonRefs(COMPARISON, result.get("x-actions"), definitions);
        bindComparisonRefs(COMPARISON, result.get("oneOf"), definitions);
        return result;
    }

    ObjectNode comparisonActionSchema(String action, String direction) {
        String root = COMPARISON + "#/x-actions/" + action + "/" + direction;
        ObjectNode schema = ((ObjectNode) at(root)).deepCopy();
        var definitions = JSON.createObjectNode();
        bindComparisonRefs(COMPARISON, schema, definitions);
        schema.put("$schema", DIALECT);
        schema.set("$defs", definitions);
        return schema;
    }

    private void bindComparisonRefs(String origin, JsonNode node, ObjectNode definitions) {
        if (node.isObject() && node.has("$ref")) {
            String location = resolve(origin, node.get("$ref"));
            int split = location.indexOf("#/$defs/");
            if (split < 0) throw new IllegalArgumentException("Unsupported comparison definition");
            String document = location.substring(0, split);
            String name = location.substring(split + "#/$defs/".length());
            if (!name.matches("[A-Za-z][A-Za-z0-9]*")) throw new IllegalArgumentException("Unsupported definition name");
            String local = (switch (document) {
                case COMPARISON -> "comparison.";
                case CUSTOMER -> "matching.";
                default -> throw new IllegalArgumentException("Unsupported comparison dependency");
            }) + name;
            ((ObjectNode) node).put("$ref", "#/$defs/" + local);
            if (!definitions.has(local)) {
                JsonNode source = at(location).deepCopy();
                definitions.set(local, source);
                bindComparisonRefs(document, source, definitions);
            }
        }
        node.forEach(child -> bindComparisonRefs(origin, child, definitions));
    }

    JsonSchema compile(String location) {
        if (!at(location).isObject() && !at(location).isBoolean()) {
            throw new IllegalArgumentException("Expected a schema at " + location);
        }
        try {
            JsonSchema schema = factory.getSchema(SchemaLocation.of(location), CONFIG);
            schema.initializeValidators();
            return schema;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid managed workflow schema at " + location, ex);
        }
    }

    /** Hash the named roots and their transitive $refs, not unrelated definitions or JSON member order. */
    String fingerprint(String binding, Collection<String> roots) {
        Map<String, JsonNode> parts = new TreeMap<>();
        for (String location : roots) {
            collect(location, parts);
        }
        try {
            ObjectNode contract = JSON.createObjectNode().put("binding", binding);
            contract.set("schemas", JSON.valueToTree(parts));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(contract)));
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Cannot fingerprint workflow schemas", ex);
        }
    }

    private void collect(String location, Map<String, JsonNode> parts) {
        if (parts.containsKey(location)) {
            return;
        }
        int hash = location.indexOf('#');
        String id = hash < 0 ? location : location.substring(0, hash);
        JsonNode node = at(location);
        if (hash < 0) {
            ObjectNode root = node.deepCopy();
            root.remove("$defs"); // Definitions enter the digest only when reached by reference.
            node = root;
        }
        parts.put(location, node);
        parts.put(location, canonical(node, ref -> collect(resolve(id, ref), parts)));
    }

    private static JsonNode canonical(JsonNode value, Consumer<JsonNode> refs) {
        if (value.isObject()) {
            Map<String, JsonNode> fields = new TreeMap<>();
            value.fields().forEachRemaining(field -> fields.put(field.getKey(), field.getValue()));
            ObjectNode result = JSON.createObjectNode();
            fields.forEach((key, child) -> {
                if ("$ref".equals(key)) {
                    refs.accept(child);
                }
                result.set(key, canonical(child, refs));
            });
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = JSON.createArrayNode();
            value.forEach(child -> result.add(canonical(child, refs)));
            return result;
        }
        return value;
    }
}
