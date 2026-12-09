package com.bkanent.marketing.draft;

import com.fasterxml.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Reject clear real-photo claims; the human decision still covers contextual misrepresentation. */
public final class AiImageClaims {
    private static final Pattern MISREPRESENTATION = Pattern.compile(
            "实拍|真实照片|现场照片|现场拍摄|房屋现状证明|实际装修证明|实际户型证明|所见即所得|realphoto|actualphoto");
    private static final String PROPERTY_FACT = "(?:房屋现状|真实现状|实际装修|实际户型|实际房况|房屋状况|装修现状|房况)";
    private static final String IMAGE_NOUN = "(?:效果图|示意图|图片|图像|图)";
    private static final String IMAGE_NUMBER = "(?:[0-9]{1,2}|[一二两三四五六七八九十]{1,2})";
    private static final String IMAGE = "(?:(?:第" + IMAGE_NUMBER + "|最后一|最前一)张(?:" + IMAGE_NOUN + ")?"
            + "|图" + IMAGE_NUMBER + "|首图|末图|(?:上述|以上|此|本|上)?" + IMAGE_NOUN + ")";
    private static final Pattern IMAGE_AS_EVIDENCE = Pattern.compile(
            PROPERTY_FACT + "(?:请)?(?:以" + IMAGE + "为准|(?:详?见|参见|请看)" + IMAGE + ")"
                    + "|(?:看|通过|根据)" + IMAGE + "(?:即|就)?可(?:以)?(?:确认|核实|证明)(?:本房|房屋)?"
                    + PROPERTY_FACT);
    private static final Pattern DISCLAIMER = Pattern.compile("非实拍|不是实拍|不得作为(?:房屋现状|实际装修|实际户型)证明");

    private AiImageClaims() { }

    public static boolean misrepresents(JsonNode draft) {
        return unsafe(draft.path("title").textValue()) || unsafe(draft.path("body").textValue());
    }

    private static boolean unsafe(String text) {
        if (text == null) return true;
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Z}\\p{P}\\p{Cf}\\s]", "");
        String withoutDisclaimers = DISCLAIMER.matcher(normalized).replaceAll("");
        return MISREPRESENTATION.matcher(withoutDisclaimers).find()
                || IMAGE_AS_EVIDENCE.matcher(withoutDisclaimers).find();
    }
}
