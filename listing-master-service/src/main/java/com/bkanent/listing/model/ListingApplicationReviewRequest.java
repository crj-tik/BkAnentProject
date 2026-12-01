package com.bkanent.listing.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.io.IOException;
import java.util.HashSet;

/** 审核精确申请版本；审核身份和资源范围不来自请求体。 */
@JsonDeserialize(using = ListingApplicationReviewRequest.Input.class)
public record ListingApplicationReviewRequest(String requestId, Long expectedSubmittedVersion,
                                              String decision, String reason) {
    public static final class Input extends JsonDeserializer<ListingApplicationReviewRequest> {
        @Override public ListingApplicationReviewRequest deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            if (!parser.hasToken(JsonToken.START_OBJECT)) throw invalid(parser);
            var seen = new HashSet<String>();
            String requestId = null, decision = null, reason = null;
            Long version = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (!parser.hasToken(JsonToken.FIELD_NAME)) throw invalid(parser);
                String field = parser.currentName();
                if (!seen.add(field)) throw invalid(parser);
                JsonToken token = parser.nextToken();
                switch (field) {
                    case "requestId", "decision" -> {
                        if (token != JsonToken.VALUE_STRING) throw invalid(parser);
                        if (field.equals("requestId")) requestId = parser.getText(); else decision = parser.getText();
                    }
                    case "reason" -> {
                        if (token != JsonToken.VALUE_NULL && token != JsonToken.VALUE_STRING) throw invalid(parser);
                        reason = token == JsonToken.VALUE_NULL ? null : parser.getText();
                    }
                    case "expectedSubmittedVersion" -> {
                        if (token != JsonToken.VALUE_NUMBER_INT) throw invalid(parser);
                        version = parser.getLongValue();
                    }
                    default -> throw invalid(parser);
                }
            }
            if (requestId == null || version == null || decision == null) throw invalid(parser);
            return new ListingApplicationReviewRequest(requestId, version, decision, reason);
        }
        private static JsonMappingException invalid(JsonParser parser) {
            return JsonMappingException.from(parser, "Invalid listing review request");
        }
    }
}
