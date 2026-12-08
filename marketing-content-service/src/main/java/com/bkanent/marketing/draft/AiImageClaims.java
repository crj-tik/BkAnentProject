package com.bkanent.marketing.draft;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Reject clear real-photo claims; the human decision still covers contextual misrepresentation. */
final class AiImageClaims {
    private static final Pattern MISREPRESENTATION = Pattern.compile(
            "实拍|真实照片|现场照片|现场拍摄|房屋现状证明|实际装修证明|实际户型证明|所见即所得|realphoto|actualphoto");
    private static final Pattern DISCLAIMER = Pattern.compile("非实拍|不是实拍|不得作为(?:房屋现状|实际装修|实际户型)证明");

    private AiImageClaims() { }

    static boolean misrepresents(String title, String body) {
        return unsafe(title) || unsafe(body);
    }

    private static boolean unsafe(String text) {
        if (text == null) return true;
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Z}\\p{P}\\p{Cf}\\s]", "");
        return MISREPRESENTATION.matcher(DISCLAIMER.matcher(normalized).replaceAll("")).find();
    }
}
