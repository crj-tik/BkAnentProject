package com.bkanent.customer.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;

import java.io.IOException;

/** 防止 JSON 默认把小数、字符串或布尔值转换成星级。 */
public final class ViewingFeedbackRating extends JsonDeserializer<Integer> {
    @Override
    public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
            return context.reportInputMismatch(Integer.class, "星级必须是1至5的整数");
        }
        int rating = parser.getIntValue();
        if (!CustomerActualViewingService.validRating(rating)) {
            return context.reportInputMismatch(Integer.class, "星级必须是1至5的整数");
        }
        return rating;
    }
}
