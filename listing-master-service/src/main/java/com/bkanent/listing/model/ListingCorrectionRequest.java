package com.bkanent.listing.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.LongNode;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** 保留字段出现信息，使只改挂牌价的请求不会覆盖其他资料。 */
@JsonDeserialize(using = ListingCorrectionRequest.Input.class)
public record ListingCorrectionRequest(long expectedVersion, Map<String, JsonNode> fields) {
    public ListingCorrectionRequest {
        fields = Map.copyOf(fields);
    }

    public static final class Input extends JsonDeserializer<ListingCorrectionRequest> {
        @Override public ListingCorrectionRequest deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            if (!parser.hasToken(JsonToken.START_OBJECT)) throw invalid(parser);
            var fields = new LinkedHashMap<String, JsonNode>();
            Long version = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (!parser.hasToken(JsonToken.FIELD_NAME)) throw invalid(parser);
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                if ("expectedVersion".equals(field)) {
                    if (version != null || token != JsonToken.VALUE_NUMBER_INT) throw invalid(parser);
                    version = parser.getLongValue();
                } else {
                    if (fields.containsKey(field) || token == null) throw invalid(parser);
                    JsonNode value = switch (field) {
                        case "area", "askingPriceYuan", "totalPrice" -> {
                            if (!token.isNumeric()) throw invalid(parser);
                            yield DecimalNode.valueOf(parser.getDecimalValue());
                        }
                        case "brokerId", "ownerCustomerId" -> {
                            if (token == JsonToken.VALUE_NULL) yield parser.readValueAsTree();
                            if (token != JsonToken.VALUE_NUMBER_INT) throw invalid(parser);
                            yield LongNode.valueOf(parser.getLongValue());
                        }
                        default -> parser.readValueAsTree();
                    };
                    fields.put(field, value);
                }
            }
            if (version == null || parser.getParsingContext().inRoot() && parser.nextToken() != null) throw invalid(parser);
            return new ListingCorrectionRequest(version, fields);
        }

        private static JsonMappingException invalid(JsonParser parser) {
            return JsonMappingException.from(parser, "Invalid listing correction input");
        }
    }
}
