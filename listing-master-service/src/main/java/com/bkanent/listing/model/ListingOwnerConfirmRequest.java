package com.bkanent.listing.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.util.HashSet;

/** 绑定的是 Customer 档案 ID，房源归属和原业主由服务端读取。 */
@JsonDeserialize(using = ListingOwnerConfirmRequest.Input.class)
public record ListingOwnerConfirmRequest(String requestId, Long expectedVersion, Long expectedDelistRecordId,
                                         Long ownerCustomerId) {
    public static final class Input extends JsonDeserializer<ListingOwnerConfirmRequest> {
        @Override
        public ListingOwnerConfirmRequest deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            if (!parser.hasToken(JsonToken.START_OBJECT)) throw invalid(parser);
            var seen = new HashSet<String>();
            String requestId = null;
            Long version = null, cycle = null, owner = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (!parser.hasToken(JsonToken.FIELD_NAME)) throw invalid(parser);
                String field = parser.currentName();
                if (!seen.add(field)) throw invalid(parser);
                JsonToken token = parser.nextToken();
                if ("requestId".equals(field)) {
                    if (token != JsonToken.VALUE_STRING) throw invalid(parser);
                    requestId = parser.getText();
                    continue;
                }
                if ("expectedDelistRecordId".equals(field) && token == JsonToken.VALUE_NULL) continue;
                if (token != JsonToken.VALUE_NUMBER_INT) throw invalid(parser);
                switch (field) {
                    case "expectedVersion" -> version = parser.getLongValue();
                    case "expectedDelistRecordId" -> cycle = parser.getLongValue();
                    case "ownerCustomerId" -> owner = parser.getLongValue();
                    default -> throw invalid(parser);
                }
            }
            if (requestId == null || version == null || owner == null) throw invalid(parser);
            if (parser.getParsingContext().inRoot() && parser.nextToken() != null) throw invalid(parser);
            return new ListingOwnerConfirmRequest(requestId, version, cycle, owner);
        }

        private static JsonMappingException invalid(JsonParser parser) {
            return JsonMappingException.from(parser, "Invalid listing owner association request");
        }
    }
}
