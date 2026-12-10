package com.bkanent.marketing.campaign.xiaohongshu;

import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.PublicationLoginQrStore;
import com.bkanent.marketing.campaign.VerifiedPublicationPort;
import com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuLoginTransport.AccountStatus.*;
import static com.bkanent.marketing.campaign.xiaohongshu.XiaohongshuLoginTransport.Operation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XiaohongshuLoginTransportTest {
    private static final String USER_ID = "0123456789abcdef01234567";
    private static final String LOGGED_OUT_REPLY = "{\"success\":true,\"data\":{\"is_logged_in\":false}}";
    private static final String INITIALIZED = """
            {"protocolVersion":"2025-03-26","capabilities":{"tools":{}},"serverInfo":{"name":"fixture"}}
            """;
    // Synthetic PNG, not channel data.
    private static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aYz8AAAAASUVORK5CYII=";
    private static final String DEADLINE = "2026-12-04 15:04:05";
    private static final String QR = """
            {"content":[{"type":"text","text":"请用小红书 App 在 %s 前扫码登录 👇"},
            {"type":"image","mimeType":"image/png","data":"%s"}]}
            """.formatted(DEADLINE, PNG).strip().replace("\n", "");
    private static final Instant NOW = Instant.parse("2026-12-04T07:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void onlyExactStructuredAccountIdMatches() {
        assertEquals(MATCHED, login("\"user_id\":\"" + USER_ID + "\",\"username\":\"different nickname\""));
        assertEquals(DIFFERENT_ACCOUNT, login("\"user_id\":\"Other\",\"username\":\"" + USER_ID + "\""));
        assertEquals(DIFFERENT_ACCOUNT, login("\"user_id\":\"" + USER_ID.toUpperCase(java.util.Locale.ROOT) + "\""));
        assertEquals(IDENTITY_UNVERIFIED, login("\"username\":\"" + USER_ID + "\""));
        assertEquals(IDENTITY_UNVERIFIED, login("\"user_id\":123"));
        assertEquals(UNAVAILABLE, login("\"user_id\":\"" + USER_ID + "\",\"user_id\":\"Other\""));
    }

    @Test
    void redirectBadMediaAndExchangeFailureAreUnavailable() {
        assertEquals(UNAVAILABLE, transport((op, body, protocol, session) -> reply(302, "application/json",
                LOGGED_OUT_REPLY)).checkLoginStatus());
        assertEquals(UNAVAILABLE, transport((op, body, protocol, session) -> reply(200, "text/html",
                LOGGED_OUT_REPLY)).checkLoginStatus());
        assertEquals(UNAVAILABLE, transport((op, body, protocol, session) -> {
            throw new IOException("upstream payload that must not be exposed");
        }).checkLoginStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"user_id\":\"Other\"", "\"username\":\"Other\"", "\"user_id\":\"0123456789abcdef01234567\""})
    void onlyAnExplicitLoggedOutStatusCanStartQrAcquisition(String fields) {
        var transport = transport((op, request, protocol, session) -> {
            assertEquals(LOGIN_STATUS, op);
            return reply(200, "application/json", loggedIn(fields));
        });
        assertFalse(transport.acquireLoginQr((expiry, bytes) -> fail("No QR delivery")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void qrHandshakeAndCorrelationDeliverOnlyToProtectedConsumer(boolean useSse) {
        List<XiaohongshuLoginTransport.Operation> operations = new ArrayList<>();
        AtomicReference<byte[]> borrowed = new AtomicReference<>();
        var transport = transport((op, request, protocol, session) -> {
            operations.add(op);
            if (op == LOGIN_STATUS) {
                assertNull(request);
                assertNull(session);
                return reply(200, "application/json; charset=utf-8", LOGGED_OUT_REPLY);
            }
            JsonNode rpc = JSON.readTree(request);
            assertEquals("2.0", rpc.path("jsonrpc").asText());
            String id = rpc.path("id").asText();
            switch (op) {
                case MCP_INITIALIZE -> {
                    assertEquals("initialize", rpc.path("method").asText());
                    assertFalse(id.isEmpty());
                    assertNull(protocol);
                    assertNull(session);
                    return new XiaohongshuLoginTransport.Reply(200, "application/json", envelope(id, INITIALIZED),
                            List.of("test-session"));
                }
                case MCP_INITIALIZED -> {
                    assertEquals("notifications/initialized", rpc.path("method").asText());
                    assertFalse(rpc.has("id"));
                    assertEquals("2025-03-26", protocol);
                    assertEquals("test-session", session);
                    return reply(202, null, null);
                }
                case MCP_LOGIN_QR -> {
                    assertEquals("tools/call", rpc.path("method").asText());
                    assertEquals("get_login_qrcode", rpc.path("params").path("name").asText());
                    assertTrue(rpc.path("params").path("arguments").isObject());
                    assertTrue(rpc.path("params").path("arguments").isEmpty());
                    assertEquals("2025-03-26", protocol);
                    assertEquals("test-session", session);
                    String body = envelope(id, QR);
                    if (useSse) {
                        return reply(200, "text/event-stream", "event: message\r\ndata: " + body + "\r\n\r\n");
                    }
                    return reply(200, "application/json", body);
                }
                default -> throw new AssertionError(op);
            }
        });
        assertTrue(transport.acquireLoginQr((expiry, bytes) -> {
            assertEquals(Instant.parse("2026-12-04T07:04:05Z"), expiry);
            assertArrayEquals(Base64.getDecoder().decode(PNG), bytes);
            borrowed.set(bytes);
        }));
        assertArrayEquals(new byte[borrowed.get().length], borrowed.get());
        assertEquals(List.of(LOGIN_STATUS, MCP_INITIALIZE, MCP_INITIALIZED, MCP_LOGIN_QR), operations);
    }

    @Test
    void refusesWrongCorrelationDuplicateFieldsSessionSwapMultipleEventsErrorsAndExpiredQr() {
        assertNoQr((id) -> reply(200, "application/json", envelope("wrong", QR)));
        assertNoQr((id) -> reply(200, "application/json", envelope(id, QR).replace("\"result\":", "\"id\":\"x\",\"result\":")));
        assertNoQr((id) -> new XiaohongshuLoginTransport.Reply(200, "application/json", envelope(id, QR), List.of("other")));
        assertNoQr((id) -> reply(200, "text/event-stream", ("data: " + envelope(id, QR) + "\n\n").repeat(2)));
        assertNoQr((id) -> reply(200, "text/event-stream", "data: " + envelope(id, QR)));
        assertNoQr((id) -> reply(200, "application/json", envelope(id, QR).replace("\"result\":", "\"error\":{},\"result\":")));
        assertNoQr((id) -> reply(200, "application/json", envelope(id, QR.replace(DEADLINE, "2026-12-04 15:00:00"))));
        assertNoQr((id) -> reply(200, "application/json", envelope(id, QR.replace(DEADLINE, "2026-12-04 15:11:00"))));
        assertNoQr((id) -> reply(200, "application/json", " ".repeat(2 * 1024 * 1024 + 1)));
        assertEquals("XiaohongshuReply[redacted]", reply(200, "application/json", QR).toString());
    }

    @Test
    void abortsBeforeQrIfInitializeNegotiationFails() {
        for (List<String> sessions : List.of(List.of("same", "same"), List.of("with space"))) {
            var transport = transport((op, request, protocol, session) -> switch (op) {
                case LOGIN_STATUS -> reply(200, "application/json", LOGGED_OUT_REPLY);
                case MCP_INITIALIZE -> new XiaohongshuLoginTransport.Reply(200, "application/json",
                        envelope(JSON.readTree(request).path("id").asText(), INITIALIZED), sessions);
                default -> throw new AssertionError(op);
            });
            assertFalse(transport.acquireLoginQr((expiry, bytes) -> fail("No QR delivery")));
        }
    }

    @Test
    void clearsBorrowedBytesEvenWhenProtectedConsumerFails() {
        var transport = transport(qrExchange(id -> reply(200, "application/json", envelope(id, QR))));
        var borrowed = new AtomicReference<byte[]>();
        assertFalse(transport.acquireLoginQr((expiry, bytes) -> {
            borrowed.set(bytes);
            throw new IllegalStateException("fixture sink failed");
        }));
        assertArrayEquals(new byte[borrowed.get().length], borrowed.get());
    }

    @Test
    void checksStableIdentityBeforeExactlyOneMcpPublishAndKeepsTransportLossUnknown() {
        var operations = new ArrayList<XiaohongshuLoginTransport.Operation>();
        var transport = transport((op, request, protocol, session) -> {
            operations.add(op);
            return switch (op) {
                case MCP_INITIALIZE -> reply(200, "application/json", envelope(JSON.readTree(request).path("id").asText(), INITIALIZED));
                case MCP_INITIALIZED -> reply(202, null, null);
                case LOGIN_STATUS -> reply(200, "application/json", loggedIn("\"user_id\":\"" + USER_ID + "\""));
                case MCP_PUBLISH -> {
                    var payload = JSON.readTree(request).path("params");
                    assertEquals("publish_content", payload.path("name").asText());
                    assertEquals("Reviewed title", payload.at("/arguments/title").asText());
                    assertEquals("Reviewed copy", payload.at("/arguments/content").asText());
                    assertEquals("fixture.png", payload.at("/arguments/images/0").asText());
                    throw new IOException("fixture lost response");
                }
                case MCP_LOGIN_QR -> throw new AssertionError("Delivery must not request a QR");
            };
        });
        assertEquals(com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus.OUTCOME_UNKNOWN,
                transport.publish("Reviewed title", "Reviewed copy", List.of("fixture.png"), NOW.plusSeconds(2)));
        assertEquals(List.of(MCP_INITIALIZE, MCP_INITIALIZED, LOGIN_STATUS, MCP_PUBLISH), operations);
    }

    @Test
    void returnsPinnedAcknowledgementAndRechecksCurrentMaterialsBeforeTheToolCall() {
        var sends = new java.util.concurrent.atomic.AtomicInteger();
        var transport = transport((op, request, protocol, session) -> switch (op) {
            case MCP_INITIALIZE -> reply(200, "application/json", envelope(JSON.readTree(request).path("id").asText(), INITIALIZED));
            case MCP_INITIALIZED -> reply(202, null, null);
            case LOGIN_STATUS -> reply(200, "application/json", loggedIn("\"user_id\":\"" + USER_ID + "\""));
            case MCP_PUBLISH -> {
                sends.incrementAndGet();
                String outcome = """
                        {"content":[{"type":"text","text":"内容发布成功: &{Title:标题 Content:正文 Images:1 AtUsers:[] Status:发布完成}"}]}
                        """;
                yield reply(200, "application/json", envelope(JSON.readTree(request).path("id").asText(), outcome));
            }
            case MCP_LOGIN_QR -> throw new AssertionError("Delivery must not request a QR");
        });
        assertEquals(com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus.FAILED,
                transport.publish("标题", "正文", List.of("fixture.png"), NOW.plusSeconds(3), () -> false));
        assertEquals(0, sends.get());
        assertEquals(com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus.SUCCEEDED,
                transport.publish("标题", "正文", List.of("fixture.png"), NOW.plusSeconds(3), () -> true));
        assertEquals(1, sends.get());
    }

    @Test
    void rejectsAnotherAccountOrExpiredConfirmationBeforePublish() {
        for (var deadline : List.of(NOW, NOW.plusSeconds(3))) {
            var transport = transport((op, request, protocol, session) -> switch (op) {
                case MCP_INITIALIZE -> reply(200, "application/json", envelope(JSON.readTree(request).path("id").asText(), INITIALIZED));
                case MCP_INITIALIZED -> reply(202, null, null);
                case LOGIN_STATUS -> reply(200, "application/json", loggedIn("\"user_id\":\"different-account\""));
                case MCP_LOGIN_QR, MCP_PUBLISH -> throw new AssertionError("Unverified input must not trigger a tool call");
            });
            assertEquals(com.bkanent.marketing.campaign.VerifiedPublicationPort.DeliveryStatus.FAILED,
                    transport.publish("Reviewed title", "Reviewed copy", List.of("fixture.png"), deadline));
        }
    }

    @Test
    void registeredDeliveryAdapterPassesOnlyExactFrozenBytesToThePinnedMcpTool(@TempDir Path work) throws Exception {
        var staging = Files.createDirectory(work.resolve("isolated-channel-staging"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var approved = mock(ApprovedPublicationContent.class);
        var artifacts = mock(ReviewedImageArtifacts.class);
        var codes = mock(PublicationLoginQrStore.class);
        var channel = new DepartmentPublicationAuthority.Channel(47, 14, USER_ID, "fixed-endpoint", 9, true);
        var contentRef = JSON.createObjectNode().put("contentId", "fixture-approved").put("revision", 3);
        var document = JSON.createObjectNode();
        var draft = document.putObject("draft").put("title", "标题").put("body", "正文");
        draft.set("ref", contentRef);
        UUID uuid = UUID.randomUUID();
        String digest = "a".repeat(64);
        var use = new DepartmentPublicationAuthority.Use("fixture-approved", 3, digest, uuid.toString(), 2, digest, "MARKETING");
        var image = new ImageRef(uuid, 2, digest);
        var original = Base64.getDecoder().decode(PNG);
        var frozen = new VerifiedPublicationPort.PreparedContent(document, List.of(use));
        when(approved.find(contentRef, channel)).thenReturn(frozen);
        when(artifacts.matchesManifest("fixture-approved", 3, draft)).thenReturn(true);
        when(artifacts.isCurrent(image)).thenReturn(true);
        when(artifacts.read("fixture-approved", 3, image)).thenReturn(original);
        var exchanges = new AtomicInteger();
        var deliveries = new AtomicInteger();
        var path = new AtomicReference<Path>();
        var liveClock = Clock.systemUTC();
        try (var transport = new XiaohongshuLoginTransport(USER_ID, ZoneOffset.UTC, liveClock,
                (op, request, protocol, session) -> {
                    exchanges.incrementAndGet();
                    return switch (op) {
                        case LOGIN_STATUS -> reply(200, "application/json", loggedIn("\"user_id\":\"" + USER_ID + "\""));
                        case MCP_INITIALIZE -> new XiaohongshuLoginTransport.Reply(200, "application/json",
                                envelope(JSON.readTree(request).path("id").asText(), INITIALIZED), List.of("fixed-session"));
                        case MCP_INITIALIZED -> reply(202, null, null);
                        case MCP_PUBLISH -> {
                            deliveries.incrementAndGet();
                            var requestTree = JSON.readTree(request);
                            assertEquals("tools/call", requestTree.path("method").asText());
                            assertEquals("publish_content", requestTree.at("/params/name").asText());
                            assertEquals("fixed-session", session);
                            assertEquals("标题", requestTree.at("/params/arguments/title").asText());
                            assertEquals("正文", requestTree.at("/params/arguments/content").asText());
                            var staged = Path.of(requestTree.at("/params/arguments/images/0").asText());
                            assertTrue(staged.startsWith(staging));
                            assertEquals(PosixFilePermissions.fromString("r--------"), Files.getPosixFilePermissions(staged));
                            assertArrayEquals(original, Files.readAllBytes(staged));
                            path.set(staged);
                            yield reply(200, "application/json", envelope(requestTree.path("id").asText(),
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"内容发布成功: &{Title:标题 Content:正文 Images:1 AtUsers:[] Status:发布完成}\"}]}"));
                        }
                        case MCP_LOGIN_QR -> throw new AssertionError("不在发布过程中索取二维码");
                    };
                })) {
            var registered = new XiaohongshuLoginConfiguration().xiaohongshuPublicationPort(transport,
                    approved, codes, artifacts, USER_ID, "fixed-endpoint", staging.toString());
            var other = new DepartmentPublicationAuthority.Channel(47, 14, USER_ID, "other-endpoint", 9, true);
            assertNull(registered.resolveApprovedContent(contentRef, other));
            assertNull(registered.loginReference(other, 42, liveClock.millis() + 30_000));
            assertEquals(VerifiedPublicationPort.DeliveryStatus.FAILED,
                    registered.publish(other, frozen, liveClock.instant().plusSeconds(10)).status());
            assertEquals(0, exchanges.get());
            assertEquals(frozen, registered.resolveApprovedContent(contentRef, channel));
            assertEquals(VerifiedPublicationPort.DeliveryStatus.SUCCEEDED,
                    registered.publish(channel, frozen, liveClock.instant().plusSeconds(10)).status());
            assertEquals(1, deliveries.get());
            assertNotNull(path.get());
            assertFalse(Files.exists(path.get()));
            assertFalse(Files.exists(path.get().getParent()));
            verifyNoInteractions(codes);
        }
    }

    private static void assertNoQr(java.util.function.Function<String, XiaohongshuLoginTransport.Reply> reply) {
        assertFalse(transport(qrExchange(reply)).acquireLoginQr((expiry, bytes) -> fail("No QR delivery")));
    }

    private static XiaohongshuLoginTransport.Exchange qrExchange(
            java.util.function.Function<String, XiaohongshuLoginTransport.Reply> reply) {
        return (op, request, protocol, session) -> switch (op) {
            case LOGIN_STATUS -> reply(200, "application/json", LOGGED_OUT_REPLY);
            case MCP_INITIALIZE -> reply(200, "application/json", envelope(JSON.readTree(request).path("id").asText(), INITIALIZED));
            case MCP_INITIALIZED -> reply(202, null, null);
            case MCP_LOGIN_QR -> reply.apply(JSON.readTree(request).path("id").asText());
            case MCP_PUBLISH -> throw new AssertionError("Login must not publish");
        };
    }

    private static XiaohongshuLoginTransport.AccountStatus login(String fields) {
        return transport((op, request, protocol, session) -> {
            assertEquals(LOGIN_STATUS, op);
            return reply(200, "application/json", loggedIn(fields));
        }).checkLoginStatus();
    }

    private static String loggedIn(String fields) {
        return "{\"success\":true,\"data\":{\"is_logged_in\":true," + fields + "}}";
    }

    private static String envelope(String id, String result) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":" + result + "}";
    }

    private static XiaohongshuLoginTransport.Reply reply(int status, String kind, String body) {
        return new XiaohongshuLoginTransport.Reply(status, kind, body, List.of());
    }

    private static XiaohongshuLoginTransport transport(XiaohongshuLoginTransport.Exchange exchange) {
        return new XiaohongshuLoginTransport(USER_ID, ZoneId.of("Asia/Shanghai"), CLOCK, exchange);
    }
}
