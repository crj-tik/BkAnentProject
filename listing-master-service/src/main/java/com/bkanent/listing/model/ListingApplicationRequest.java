package com.bkanent.listing.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/** The client identifies its request and expected draft/cycle; it supplies no submission facts. */
@JsonDeserialize(using = ListingApplicationRequest.Input.class)
public record ListingApplicationRequest(String requestId, Long expectedVersion, Long expectedDelistRecordId) {
    /** Local closed input contract; do not enable scalar coercion or silently ignore extra/duplicate keys. */
    public static final class Input extends JsonDeserializer<ListingApplicationRequest> {
        @Override
        public ListingApplicationRequest deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.START_OBJECT)) throw invalidInput(parser);
            Set<String> seen = new HashSet<>();
            String requestId = null;
            Long version = null;
            Long cycle = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (!parser.hasToken(JsonToken.FIELD_NAME)) throw invalidInput(parser);
                String field = parser.currentName();
                if (!seen.add(field)) throw invalidInput(parser);
                JsonToken value = parser.nextToken();
                switch (field) {
                    case "requestId" -> {
                        if (value != JsonToken.VALUE_STRING) throw invalidInput(parser);
                        requestId = parser.getText();
                    }
                    case "expectedVersion" -> version = readLong(parser);
                    case "expectedDelistRecordId" -> cycle = value == JsonToken.VALUE_NULL ? null : readLong(parser);
                    default -> throw invalidInput(parser);
                }
            }
            if (requestId == null || version == null) throw invalidInput(parser);
            return new ListingApplicationRequest(requestId, version, cycle);
        }

        private static long readLong(JsonParser parser) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) throw invalidInput(parser);
            return parser.getLongValue(); // also rejects overflow
        }

        private static JsonMappingException invalidInput(JsonParser parser) {
            return JsonMappingException.from(parser, "Invalid listing application request");
        }
    }
}
