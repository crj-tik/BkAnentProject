package com.bkanent.marketing.campaign.xiaohongshu;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Optional;

import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.LoginState.LOGGED_IN;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.LoginState.LOGGED_OUT;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.LoginState.UNKNOWN;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.PublishOutcome.FAILED;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.PublishOutcome.OUTCOME_UNKNOWN;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.PublishOutcome.SUCCEEDED;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.parseHttpImagePublish;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.parseHttpLoginStatus;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.parseMcpImagePublish;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.parseMcpLoginQr;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuProtocolParser.parseMcpLoginStatus;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XiaohongshuProtocolParserTest {
    private static final String UPSTREAM_USER_ID = "0123456789abcdef01234567";
    private static final String MCP_LOGGED_IN = "✅ 已登录\\n用户名: %s\\n\\n你可以使用其他功能了。";
    private static final String MCP_PUBLISHED = "内容发布成功: &{Title:标题 Content:正文 Images:2 AtUsers:[] Status:发布完成}";
    private static final String QR_PROMPT = "请用小红书 App 在 2026-12-04 15:04:05 前扫码登录 👇";
    // Synthetic 1x1 PNG; no session or QR data from the channel.
    private static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aYz8AAAAASUVORK5CYII=";

    @Test
    void mcpLoginReportsOnlyDisplayNicknameEvenWhenItLooksLikeUserId() {
        var status = parseMcpLoginStatus(mcpText(MCP_LOGGED_IN.formatted(UPSTREAM_USER_ID)));

        assertEquals(LOGGED_IN, status.state());
        assertEquals(Optional.of(UPSTREAM_USER_ID), status.displayNickname());
        assertTrue(parseMcpLoginStatus(mcpText(MCP_LOGGED_IN.formatted(""))).displayNickname().isEmpty());
        assertTrue(parseMcpLoginStatus(mcpText(MCP_LOGGED_IN.formatted("昵称\\nuser_id: other")))
                .displayNickname().isEmpty());
    }

    @Test
    void mcpRequiresThePinnedLoginMessageRatherThanGuessing() {
        assertEquals(LOGGED_OUT, parseMcpLoginStatus(mcpText(
                "❌ 未登录\\n\\n请使用 get_login_qrcode 工具获取二维码进行登录。")).state());
        assertEquals(UNKNOWN, parseMcpLoginStatus(mcpText("已登录 user_id: " + UPSTREAM_USER_ID)).state());
        assertEquals(UNKNOWN, parseMcpLoginStatus(mcpText(MCP_LOGGED_IN.formatted("昵称"))
                .replace("{\"content\"", "{\"isError\":true,\"content\"")).state());
        assertEquals(UNKNOWN, parseMcpLoginStatus("{\"structuredContent\":{\"is_logged_in\":true,\"user_id\":\""
                + UPSTREAM_USER_ID + "\"},\"content\":[]}").state());
    }

    @Test
    void structuredHttpLoginUsesOnlyTheCurrentStatusUserId() {
        assertEquals(Optional.of(UPSTREAM_USER_ID), parseHttpLoginStatus(200, httpData(
                "\"is_logged_in\":true,\"username\":\"昵称\",\"user_id\":\"" + UPSTREAM_USER_ID + "\"")).userId());
        var nicknameOnly = parseHttpLoginStatus(200, httpData("\"is_logged_in\":true,\"username\":\"" + UPSTREAM_USER_ID + "\""));
        assertEquals(LOGGED_IN, nicknameOnly.state());
        assertTrue(nicknameOnly.userId().isEmpty());

        var loggedOut = parseHttpLoginStatus(200, httpData("\"is_logged_in\":false,\"user_id\":\"" + UPSTREAM_USER_ID + "\""));
        assertEquals(LOGGED_OUT, loggedOut.state());
        assertTrue(loggedOut.userId().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"123", "true", "{}", "null", "\"\"", "\" id \"", "\"https://example.invalid/profile/id\""})
    void malformedStructuredIdentityRemainsAbsent(String userId) {
        var result = parseHttpLoginStatus(200, httpData("\"is_logged_in\":true,\"user_id\":" + userId));
        assertEquals(LOGGED_IN, result.state());
        assertTrue(result.userId().isEmpty());
    }

    @Test
    void missingAmbiguousOrUnsuccessfulLoginStatusIsUnknown() {
        assertEquals(UNKNOWN, parseHttpLoginStatus(200, httpData("\"is_logged_in\":\"true\"")).state());
        assertEquals(UNKNOWN, parseHttpLoginStatus(200, httpData("\"user_id\":\"" + UPSTREAM_USER_ID + "\"")).state());
        assertEquals(UNKNOWN, parseHttpLoginStatus(503, httpData("\"is_logged_in\":true")).state());
        assertEquals(UNKNOWN, parseHttpLoginStatus(200, httpData("\"is_logged_in\":false,\"is_logged_in\":true")).state());
        assertEquals(UNKNOWN, parseHttpLoginStatus(200, httpData("\"is_logged_in\":true") + "{}").state());
    }

    @Test
    void qrPayloadIsScopedToThePinnedToolShapeAndDoesNotEcho() {
        String payload = qrResult(QR_PROMPT, "image/png", PNG);
        var qr = parseMcpLoginQr(payload).orElseThrow();

        assertEquals(LocalDateTime.of(2026, 12, 4, 15, 4, 5), qr.upstreamLocalDeadline());
        byte[] copy = qr.copyPngBytes();
        copy[0] = 0;
        assertArrayEquals(Base64.getDecoder().decode(PNG), qr.copyPngBytes());
        assertEquals("LoginQr[redacted]", qr.toString());
        assertEquals(UNKNOWN, parseMcpLoginStatus(payload).state());
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(payload));
    }

    @Test
    void qrRejectsWrongMimeSignaturesLargeInputsAndLookalikeResponses() {
        assertTrue(parseMcpLoginQr(qrResult(QR_PROMPT, "image/svg+xml", PNG)).isEmpty());
        assertTrue(parseMcpLoginQr(qrResult(QR_PROMPT, "image/png", "not base64")).isEmpty());
        assertTrue(parseMcpLoginQr(qrResult(QR_PROMPT, "image/png", "dGV4dCBub3QgUE5H")).isEmpty());
        assertTrue(parseMcpLoginQr(qrResult(QR_PROMPT, "image/png", "A".repeat(1024 * 1024 + 1))).isEmpty());
        assertTrue(parseMcpLoginQr(qrResult(QR_PROMPT.replace("12-04", "02-30"), "image/png", PNG)).isEmpty());
        assertTrue(parseMcpLoginQr(qrResult("你当前已处于登录状态", "image/png", PNG)).isEmpty());
        assertTrue(parseMcpLoginQr(mcpText("你当前已处于登录状态")).isEmpty());
        assertTrue(parseMcpLoginQr(mcpText("data:image/png;base64," + PNG)).isEmpty());
        assertTrue(parseMcpLoginQr(qrResult(QR_PROMPT, "image/png", PNG)
                .replace("{\"content\"", "{\"isError\":true,\"content\"")).isEmpty());
    }

    @Test
    void imagePublishRecognizesPinnedAcknowledgementWithoutInventingAPostId() {
        assertEquals(SUCCEEDED, parseMcpImagePublish(mcpText(MCP_PUBLISHED)));
        assertEquals(SUCCEEDED, parseMcpImagePublish(mcpText(MCP_PUBLISHED.replace("正文", "正文\\npost_id: guessed"))));
        assertEquals(SUCCEEDED, parseHttpImagePublish(200, httpData(
                "\"title\":\"标题\",\"content\":\"正文\",\"images\":2,\"status\":\"发布完成\"")));
    }

    @Test
    void publishErrorsAfterPossibleDispatchDoNotProveNotPublished() {
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(mcpText("发布失败: 发布未确认成功")));
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(mcpText(MCP_PUBLISHED)
                .replace("{\"content\"", "{\"isError\":true,\"content\"")));
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(500,
                "{\"error\":\"发布失败\",\"code\":\"PUBLISH_FAILED\",\"details\":\"发布未确认成功\"}"));
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(504, null));
        assertEquals(FAILED, parseHttpImagePublish(400, "{\"error\":\"请求参数错误\",\"code\":\"INVALID_REQUEST\"}"));
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(500, "{\"error\":\"请求参数错误\",\"code\":\"INVALID_REQUEST\"}"));
    }

    @Test
    void genericSuccessMissingResultsAndEmbeddedClaimsDoNotConfirmPublish() {
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(200, httpData("\"message\":\"发布成功\",\"post_id\":\"id\"")));
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(200, httpData("\"status\":\"发布完成\"")));
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(200, httpData(
                "\"title\":\"标题\",\"content\":\"正文\",\"video\":\"path\",\"status\":\"发布完成\"")));
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(200, "{\"success\":\"true\",\"data\":{\"status\":\"发布完成\"}}"));
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(mcpText("发布成功")));
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(mcpText("quoted: " + MCP_PUBLISHED)));
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(mcpText("内容发布成功: &{Title:标题 Status:发布完成}")));
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(mcpText(MCP_PUBLISHED.replace("内容发布成功", "视频发布成功"))));
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(mcpText(MCP_PUBLISHED)
                .replace("}]}", "},{\"type\":\"text\",\"text\":\"other\"}]}")));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"{", "null", "[]", "{\"content\":[]}", "{\"isError\":\"false\",\"content\":[]}"})
    void malformedOrMissingRepliesFailClosed(String reply) {
        assertEquals(UNKNOWN, parseMcpLoginStatus(reply).state());
        assertEquals(UNKNOWN, parseHttpLoginStatus(200, reply).state());
        assertTrue(parseMcpLoginQr(reply).isEmpty());
        assertEquals(OUTCOME_UNKNOWN, parseMcpImagePublish(reply));
        assertEquals(OUTCOME_UNKNOWN, parseHttpImagePublish(200, reply));
    }

    private static String httpData(String fields) {
        return "{\"success\":true,\"data\":{" + fields + "}}";
    }

    private static String mcpText(String jsonEscapedText) {
        return "{\"content\":[{\"type\":\"text\",\"text\":\"" + jsonEscapedText + "\"}]}";
    }

    private static String qrResult(String prompt, String mime, String base64) {
        return "{\"content\":[{\"type\":\"text\",\"text\":\"%s\"},{\"type\":\"image\",\"mimeType\":\"%s\",\"data\":\"%s\"}]}"
                .formatted(prompt, mime, base64);
    }
}
