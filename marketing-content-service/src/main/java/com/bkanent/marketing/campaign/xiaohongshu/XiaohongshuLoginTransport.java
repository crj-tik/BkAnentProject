package com.bkanent.marketing.campaign.xiaohongshu;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** Read-only channel preparation (LR-197 / KI-293); proves neither publish permission nor durable readiness. */
final class XiaohongshuLoginTransport implements AutoCloseable {
    private static final String PREFERRED_PROTOCOL = "2025-06-18";
    private static final List<String> PROTOCOLS = List.of(PREFERRED_PROTOCOL, "2025-03-26");
    private static final Pattern PLATFORM_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern SESSION_ID = Pattern.compile("[\\x21-\\x7E]{1,256}");
    private static final int MAX_REPLY_CHARS = 2 * 1024 * 1024;
    private static final Duration MAX_QR_LIFETIME = Duration.ofMinutes(10);
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                            .maxStringLength(1024 * 1024).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    enum AccountStatus { MATCHED, LOGGED_OUT, DIFFERENT_ACCOUNT, IDENTITY_UNVERIFIED, UNAVAILABLE }

    enum Operation { LOGIN_STATUS, MCP_INITIALIZE, MCP_INITIALIZED, MCP_LOGIN_QR, MCP_PUBLISH }

    record McpSession(String protocol, String id) { }

    /** Test seam. Implementations must bind all operations and MCP session headers to one authenticated origin. */
    interface Exchange extends AutoCloseable {
        Reply send(Operation operation, String body, String protocol, String session) throws IOException;

        default Reply send(Operation operation, String body, String protocol, String session, Instant deadline) throws IOException {
            return send(operation, body, protocol, session);
        }

        @Override
        default void close() { }
    }

    record Reply(int status, String mediaType, String body, List<String> sessionHeaders) {
        @Override
        public String toString() {
            return "XiaohongshuReply[redacted]";
        }
    }

    /** Reserved for a future access-controlled, short-lived QR store; never pass a response DTO or logger. */
    interface ProtectedQrConsumer {
        /** Bytes are cleared on return and must only be copied into a protected store with this expiry. */
        void accept(Instant expiresAt, byte[] png);
    }

    private final String expectedPlatformId;
    private final ZoneId upstreamZone;
    private final Clock clock;
    private final Exchange exchange;

    XiaohongshuLoginTransport(String expectedPlatformId, ZoneId upstreamZone, Clock clock, Exchange exchange) {
        if (expectedPlatformId == null || !PLATFORM_ID.matcher(expectedPlatformId).matches()) {
            throw new IllegalArgumentException("Invalid configured Xiaohongshu platform ID");
        }
        this.expectedPlatformId = expectedPlatformId;
        this.upstreamZone = Objects.requireNonNull(upstreamZone);
        this.clock = Objects.requireNonNull(clock);
        this.exchange = Objects.requireNonNull(exchange);
    }

    AccountStatus checkLoginStatus() {
        return checkLoginStatus(clock.instant().plusSeconds(12));
    }

    private AccountStatus checkLoginStatus(Instant deadline) {
        try {
            Reply reply = exchange.send(Operation.LOGIN_STATUS, null, null, null, deadline);
            if (reply.status() != 200 || !hasMediaType(reply, "application", "json") || !boundedBody(reply)) {
                return AccountStatus.UNAVAILABLE;
            }
            var status = XiaohongshuProtocolParser.parseHttpLoginStatus(reply.status(), reply.body());
            return switch (status.state()) {
                case LOGGED_OUT -> AccountStatus.LOGGED_OUT;
                case UNKNOWN -> AccountStatus.UNAVAILABLE;
                case LOGGED_IN -> status.userId().map(id -> expectedPlatformId.equals(id)
                        ? AccountStatus.MATCHED : AccountStatus.DIFFERENT_ACCOUNT).orElse(AccountStatus.IDENTITY_UNVERIFIED);
            };
        } catch (IOException | RuntimeException e) {
            return AccountStatus.UNAVAILABLE;
        }
    }

    /** No QR output except to the injected protected consumer, and only after a fresh logged-out observation. */
    boolean acquireLoginQr(ProtectedQrConsumer consumer) {
        if (consumer == null || checkLoginStatus() != AccountStatus.LOGGED_OUT) {
            return false;
        }
        try {
            var handshake = openSession(clock.instant().plusSeconds(12));
            if (handshake == null) return false;
            var protocol = handshake.protocol();
            var session = handshake.id();

            String qrId = UUID.randomUUID().toString();
            ObjectNode call = rpc("tools/call", qrId);
            call.putObject("params").put("name", "get_login_qrcode").putObject("arguments");
            Reply qrReply = exchange.send(Operation.MCP_LOGIN_QR, call.toString(), protocol, session);
            if (!sameSession(qrReply, session)) return false;
            var qr = XiaohongshuProtocolParser.parseMcpLoginQr(rpcResult(qrReply, qrId).toString()).orElse(null);
            if (qr == null) return false;
            var local = qr.upstreamLocalDeadline();
            var offsets = upstreamZone.getRules().getValidOffsets(local);
            if (offsets.size() != 1) return false;
            Instant expiresAt = local.toInstant(offsets.get(0));
            Instant now = clock.instant();
            if (!expiresAt.isAfter(now) || expiresAt.isAfter(now.plus(MAX_QR_LIFETIME))) return false;
            byte[] png = qr.copyPngBytes();
            try {
                consumer.accept(expiresAt, png);
            } finally {
                Arrays.fill(png, (byte) 0);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private McpSession openSession(Instant deadline) throws IOException {
        String initializeId = UUID.randomUUID().toString();
        ObjectNode initialize = rpc("initialize", initializeId);
        ObjectNode params = initialize.putObject("params");
        params.put("protocolVersion", PREFERRED_PROTOCOL).putObject("capabilities");
        params.putObject("clientInfo").put("name", "bkanent-marketing").put("version", "1");
        Reply initialized = exchange.send(Operation.MCP_INITIALIZE, initialize.toString(), null, null, deadline);
        JsonNode result = rpcResult(initialized, initializeId);
        String protocol = result.path("protocolVersion").asText("");
        if (!PROTOCOLS.contains(protocol) || !result.path("capabilities").path("tools").isObject()
                || !result.path("serverInfo").path("name").isTextual()) return null;
        List<String> sessions = initialized.sessionHeaders();
        if (sessions.size() > 1 || !sessions.isEmpty() && !SESSION_ID.matcher(sessions.get(0)).matches()) return null;
        String session = sessions.isEmpty() ? null : sessions.get(0);
        Reply ack = exchange.send(Operation.MCP_INITIALIZED, rpc("notifications/initialized", null).toString(), protocol, session, deadline);
        return ack.status() == 202 && (ack.body() == null || ack.body().isEmpty()) && sameSession(ack, session)
                ? new McpSession(protocol, session) : null;
    }

    synchronized com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus publish(String title, String text,
                                                                                              List<String> stagedPaths,
                                                                                              Instant deadline) {
        return publish(title, text, stagedPaths, deadline, () -> true);
    }

    synchronized com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus publish(String title, String text,
                                                                                              List<String> stagedPaths, Instant deadline,
                                                                                              java.util.function.BooleanSupplier current) {
        var failed = com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus.FAILED;
        var unknown = com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus.OUTCOME_UNKNOWN;
        boolean invoked = false;
        try {
            var handshake = openSession(deadline);
            if (handshake == null || checkLoginStatus(deadline) != AccountStatus.MATCHED || !current.getAsBoolean()
                    || !clock.instant().isBefore(deadline)) return failed;
            String id = UUID.randomUUID().toString();
            var call = rpc("tools/call", id);
            var arguments = call.putObject("params").put("name", "publish_content").putObject("arguments");
            arguments.put("title", title).put("content", text);
            var images = arguments.putArray("images");
            stagedPaths.forEach(images::add);
            invoked = true;
            var reply = exchange.send(Operation.MCP_PUBLISH, call.toString(), handshake.protocol(), handshake.id(), deadline);
            if (sameSession(reply, handshake.id()) && XiaohongshuProtocolParser.parseMcpImagePublish(rpcResult(reply, id).toString())
                    == XiaohongshuProtocolParser.PublishOutcome.SUCCEEDED) {
                return com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus.SUCCEEDED;
            }
            return unknown;
        } catch (IOException | RuntimeException failure) {
            return invoked ? unknown : failed;
        }
    }

    private static boolean sameSession(Reply reply, String session) {
        return reply.sessionHeaders().isEmpty() || session != null && reply.sessionHeaders().equals(List.of(session));
    }

    private static ObjectNode rpc(String method, String id) {
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("method", method);
        if (id != null) {
            request.put("id", id);
        }
        return request;
    }

    private static JsonNode rpcResult(Reply reply, String id) throws JsonProcessingException {
        if (reply.status() != 200 || !boundedBody(reply)) {
            return MissingNode.getInstance();
        }
        String body;
        if (hasMediaType(reply, "application", "json")) {
            body = reply.body();
        } else if (hasMediaType(reply, "text", "event-stream")) {
            body = singleSseMessage(reply.body());
        } else {
            return MissingNode.getInstance();
        }
        JsonNode envelope = JSON.readTree(body);
        return envelope != null && "2.0".equals(envelope.path("jsonrpc").textValue())
                && id.equals(envelope.path("id").textValue()) && !envelope.has("error") && !envelope.has("method")
                && envelope.path("result").isObject() ? envelope.path("result") : MissingNode.getInstance();
    }

    private static String singleSseMessage(String body) {
        // MCP uses one JSON-RPC message for these operations. Reject multiple or incomplete data events.
        String result = null;
        StringBuilder data = new StringBuilder();
        try (var lines = new java.io.BufferedReader(new java.io.StringReader(body))) {
            for (String line; (line = lines.readLine()) != null; ) {
                if (line.isEmpty() && !data.isEmpty()) {
                    if (result != null) {
                        return "";
                    }
                    result = data.toString();
                    data.setLength(0);
                } else if (line.startsWith("data:") || line.equals("data")) {
                    String payload = line.length() <= 5 ? "" : line.substring(line.charAt(5) == ' ' ? 6 : 5);
                    data.append(payload).append('\n');
                } else if (!line.isEmpty() && !line.startsWith(":") && !line.startsWith("id:")
                        && !line.startsWith("retry:") && !line.equals("event: message")) {
                    return "";
                }
            }
        } catch (IOException e) {
            return "";
        }
        return result != null && data.isEmpty() ? result : "";
    }

    private static boolean hasMediaType(Reply reply, String type, String subtype) {
        if (reply.mediaType() == null) {
            return false;
        }
        MediaType media = MediaType.parseMediaType(reply.mediaType());
        return media.getType().equals(type) && media.getSubtype().equals(subtype)
                && (media.getCharset() == null || java.nio.charset.StandardCharsets.UTF_8.equals(media.getCharset()));
    }

    private static boolean boundedBody(Reply reply) {
        return reply.body() != null && reply.body().length() <= MAX_REPLY_CHARS;
    }

    @Override
    public void close() {
        exchange.close();
    }
}
