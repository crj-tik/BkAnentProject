package com.bkanent.marketing.campaign.xiaohongshu;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Parses operation-specific replies from xpzouying/xiaohongshu-mcp at
 * 795641f9ef051d8514b0ded54caf5a1658ce01b2 (mcp_handlers.go, mcp_server.go,
 * handlers_api.go, service.go and types.go). The caller must authenticate the
 * upstream and correlate each reply to the named operation. These methods do
 * not verify the configured department account or authorize publishing.
 */
public final class XiaohongshuProtocolParser {
    private static final String MCP_LOGGED_IN_PREFIX = "✅ 已登录\n用户名: ";
    private static final String MCP_LOGGED_IN_SUFFIX = "\n\n你可以使用其他功能了。";
    private static final String MCP_LOGGED_OUT = "❌ 未登录\n\n请使用 get_login_qrcode 工具获取二维码进行登录。";
    private static final String PUBLISH_COMPLETE = "发布完成";
    private static final String MCP_IMAGE_PUBLISH_PREFIX = "内容发布成功: &{Title:";
    private static final String MCP_IMAGE_PUBLISH_SUFFIX = "] Status:" + PUBLISH_COMPLETE + "}";
    private static final Pattern USER_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern MCP_IMAGE_PUBLISH_FIELDS = Pattern.compile(" Images:[1-9][0-9]{0,9} AtUsers:\\[");
    private static final Pattern QR_PROMPT = Pattern.compile("请用小红书 App 在 ([0-9-]{10} [0-9:]{8}) 前扫码登录 👇");
    private static final DateTimeFormatter QR_DEADLINE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
    private static final int MAX_QR_BASE64_CHARS = 1024 * 1024;
    private static final int MAX_REPLY_CHARS = 2 * MAX_QR_BASE64_CHARS;
    private static final JsonNode MISSING = MissingNode.getInstance();
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                            .maxStringLength(MAX_QR_BASE64_CHARS).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private XiaohongshuProtocolParser() {
    }

    public enum LoginState { LOGGED_IN, LOGGED_OUT, UNKNOWN }

    /** The MCP username is a display nickname, never an account ID. */
    public record McpLoginStatus(LoginState state, Optional<String> displayNickname) { }

    /**
     * Observed session state, not target account readiness. Only the current-session
     * status route exposes the structured user ID, and even a logged-in session may omit it.
     */
    public record HttpLoginStatus(LoginState state, Optional<String> userId) { }

    public enum PublishOutcome { SUCCEEDED, FAILED, OUTCOME_UNKNOWN }

    /** Accepts the MCP check_login_status tool result, not a JSON-RPC envelope. */
    public static McpLoginStatus parseMcpLoginStatus(String toolResultJson) {
        String text = singleMcpText(toolResultJson);
        if (MCP_LOGGED_OUT.equals(text)) {
            return new McpLoginStatus(LoginState.LOGGED_OUT, Optional.empty());
        }
        if (text != null && text.startsWith(MCP_LOGGED_IN_PREFIX) && text.endsWith(MCP_LOGGED_IN_SUFFIX)) {
            String nickname = text.substring(MCP_LOGGED_IN_PREFIX.length(), text.length() - MCP_LOGGED_IN_SUFFIX.length());
            return new McpLoginStatus(LoginState.LOGGED_IN, Optional.of(nickname)
                    .filter(value -> !value.isBlank() && value.length() <= 256
                            && value.codePoints().noneMatch(Character::isISOControl)));
        }
        return new McpLoginStatus(LoginState.UNKNOWN, Optional.empty());
    }

    /** Accepts only the authenticated GET /api/v1/login/status response. */
    public static HttpLoginStatus parseHttpLoginStatus(int httpStatus, String responseJson) {
        JsonNode data = httpSuccessData(httpStatus, readObject(responseJson));
        JsonNode loggedIn = data.path("is_logged_in");
        if (!loggedIn.isBoolean()) {
            return new HttpLoginStatus(LoginState.UNKNOWN, Optional.empty());
        }
        if (!loggedIn.booleanValue()) {
            return new HttpLoginStatus(LoginState.LOGGED_OUT, Optional.empty());
        }
        Optional<String> userId = Optional.ofNullable(text(data.path("user_id")))
                .filter(value -> USER_ID.matcher(value).matches());
        return new HttpLoginStatus(LoginState.LOGGED_IN, userId);
    }

    /**
     * Accepts only the MCP get_login_qrcode result. The image is scoped to this
     * method; neither login status nor publish parsing exposes image bytes.
     */
    public static Optional<LoginQr> parseMcpLoginQr(String toolResultJson) {
        JsonNode content = mcpContent(toolResultJson);
        if (content.size() != 2) {
            return Optional.empty();
        }
        String prompt = mcpText(content.get(0));
        JsonNode image = content.get(1);
        String base64 = text(image.path("data"));
        if (prompt == null || !"image".equals(text(image.path("type")))
                || !"image/png".equals(text(image.path("mimeType")))
                || base64 == null || base64.length() > MAX_QR_BASE64_CHARS) {
            return Optional.empty();
        }
        var match = QR_PROMPT.matcher(prompt);
        if (!match.matches()) {
            return Optional.empty();
        }
        try {
            LocalDateTime deadline = LocalDateTime.parse(match.group(1), QR_DEADLINE);
            byte[] png = Base64.getDecoder().decode(base64);
            if (png.length <= PNG_SIGNATURE.length || Arrays.mismatch(PNG_SIGNATURE, 0, PNG_SIGNATURE.length,
                    png, 0, PNG_SIGNATURE.length) != -1) {
                return Optional.empty();
            }
            return Optional.of(new LoginQr(deadline, png));
        } catch (IllegalArgumentException | DateTimeParseException e) {
            return Optional.empty();
        }
    }

    /**
     * Accepts the MCP publish_content tool result. The pinned handler wraps the
     * Go response in fixed success text; do not parse its user-supplied fields.
     * It does not return a post ID. A generic tool error can be post-dispatch.
     */
    public static PublishOutcome parseMcpImagePublish(String toolResultJson) {
        String text = singleMcpText(toolResultJson);
        if (text == null || !text.startsWith(MCP_IMAGE_PUBLISH_PREFIX) || !text.endsWith(MCP_IMAGE_PUBLISH_SUFFIX)) {
            return PublishOutcome.OUTCOME_UNKNOWN;
        }
        // Use only fixed boundaries. Title, body and mentions are not a structured payload.
        int body = text.indexOf(" Content:", MCP_IMAGE_PUBLISH_PREFIX.length());
        return body >= 0 && MCP_IMAGE_PUBLISH_FIELDS.matcher(text).find(body + " Content:".length())
                ? PublishOutcome.SUCCEEDED : PublishOutcome.OUTCOME_UNKNOWN;
    }

    /** Accepts the HTTP POST /api/v1/publish reply. The pinned result has no post ID. */
    public static PublishOutcome parseHttpImagePublish(int httpStatus, String responseJson) {
        JsonNode reply = readObject(responseJson);
        JsonNode data = httpSuccessData(httpStatus, reply);
        JsonNode images = data.path("images");
        if (PUBLISH_COMPLETE.equals(text(data.path("status"))) && data.path("title").isTextual()
                && data.path("content").isTextual() && images.isIntegralNumber()
                && images.canConvertToInt() && images.intValue() > 0) {
            return PublishOutcome.SUCCEEDED;
        }
        // This handler rejects malformed requests before calling the publisher.
        if (httpStatus == 400 && !reply.has("success") && !reply.has("data")
                && "INVALID_REQUEST".equals(text(reply.path("code")))
                && "请求参数错误".equals(text(reply.path("error")))) {
            return PublishOutcome.FAILED;
        }
        return PublishOutcome.OUTCOME_UNKNOWN;
    }

    private static JsonNode httpSuccessData(int status, JsonNode reply) {
        if (status != 200 || !reply.path("success").isBoolean() || !reply.path("success").booleanValue()
                || reply.has("error") || reply.has("code") || !reply.path("data").isObject()) {
            return MISSING;
        }
        return reply.path("data");
    }

    private static JsonNode mcpContent(String toolResultJson) {
        JsonNode reply = readObject(toolResultJson);
        JsonNode isError = reply.path("isError");
        JsonNode content = reply.path("content");
        if ((!isError.isMissingNode() && (!isError.isBoolean() || isError.booleanValue()))
                || reply.has("error") || reply.has("structuredContent") || !content.isArray()) {
            return MISSING;
        }
        return content;
    }

    private static String singleMcpText(String toolResultJson) {
        JsonNode content = mcpContent(toolResultJson);
        return content.size() == 1 ? mcpText(content.get(0)) : null;
    }

    private static String mcpText(JsonNode node) {
        return "text".equals(text(node.path("type"))) ? text(node.path("text")) : null;
    }

    private static String text(JsonNode node) {
        return node.textValue();
    }

    private static JsonNode readObject(String json) {
        if (json == null || json.length() > MAX_REPLY_CHARS) {
            return MISSING;
        }
        try {
            JsonNode node = JSON.readTree(json);
            return node != null && node.isObject() ? node : MISSING;
        } catch (JsonProcessingException e) {
            // Upstream replies can contain credentials, QR images and post content.
            return MISSING;
        }
    }

    /** Sensitive payload for a protected QR consumer only, not a response or audit DTO. */
    public static final class LoginQr {
        private final LocalDateTime upstreamLocalDeadline;
        private final byte[] png;

        private LoginQr(LocalDateTime upstreamLocalDeadline, byte[] png) {
            this.upstreamLocalDeadline = upstreamLocalDeadline;
            this.png = png;
        }

        /** The MCP text has no time zone; the caller must enforce expiry using the trusted upstream zone. */
        public LocalDateTime upstreamLocalDeadline() {
            return upstreamLocalDeadline;
        }

        public byte[] copyPngBytes() {
            return png.clone();
        }

        @Override
        public String toString() {
            return "LoginQr[redacted]";
        }
    }
}
