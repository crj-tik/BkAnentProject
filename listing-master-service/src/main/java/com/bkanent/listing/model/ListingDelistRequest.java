package com.bkanent.listing.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.util.HashSet;

/** The client keeps the same requestId and expectedVersion across transport retries. */
@JsonDeserialize(using = ListingDelistRequest.Input.class)
public record ListingDelistRequest(String requestId, Long expectedVersion, String reason) {
    public static final class Input extends JsonDeserializer<ListingDelistRequest> {
        @Override public ListingDelistRequest deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            if (!parser.hasToken(JsonToken.START_OBJECT)) throw invalid(parser);
            var fields = new HashSet<String>();
            String requestId = null;
            Long version = null;
            String reason = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (!parser.hasToken(JsonToken.FIELD_NAME)) throw invalid(parser);
                String field = parser.currentName();
                if (!fields.add(field)) throw invalid(parser);
                JsonToken token = parser.nextToken();
                switch (field) {
                    case "requestId" -> {
                        if (token != JsonToken.VALUE_STRING) throw invalid(parser);
                        requestId = parser.getText();
                    }
                    case "expectedVersion" -> {
                        if (token != JsonToken.VALUE_NUMBER_INT) throw invalid(parser);
                        version = parser.getLongValue();
                    }
                    case "reason" -> {
                        if (token == JsonToken.VALUE_NULL) break;
                        if (token != JsonToken.VALUE_STRING) throw invalid(parser);
                        reason = parser.getText();
                    }
                    default -> throw invalid(parser);
                }
            }
            if (requestId == null || version == null || parser.getParsingContext().inRoot() && parser.nextToken() != null) {
                throw invalid(parser);
            }
            return new ListingDelistRequest(requestId, version, reason);
        }

        private static JsonMappingException invalid(JsonParser parser) {
            return JsonMappingException.from(parser, "Invalid listing delist request");
        }
    }
}
