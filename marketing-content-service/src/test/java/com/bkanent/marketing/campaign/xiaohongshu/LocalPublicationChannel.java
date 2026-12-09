package com.bkanent.marketing.campaign.xiaohongshu;

import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.VerifiedPublicationPort;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/** In-process substitute for the remote account. Staged files are read at the actual MCP tool call. */
public final class LocalPublicationChannel {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PLATFORM_USER = "fixture-user";
    public static final DepartmentPublicationAuthority.Channel ACCOUNT =
            new DepartmentPublicationAuthority.Channel(23, 24, PLATFORM_USER, "fixture", 1, true);
    private final VerifiedPublicationPort.Delivery port;
    private final List<Submission> submissions = new ArrayList<>();

    public LocalPublicationChannel(Path directory, ApprovedPublicationContent approved, ReviewedImageArtifacts artifacts)
            throws IOException {
        this(directory, approved, artifacts, () -> false);
    }

    public LocalPublicationChannel(Path directory, ApprovedPublicationContent approved, ReviewedImageArtifacts artifacts,
                                   java.util.function.BooleanSupplier timeoutAfterInvocation) throws IOException {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        var transport = new XiaohongshuLoginTransport(PLATFORM_USER, ZoneOffset.UTC, Clock.systemUTC(),
                (operation, body, protocol, session) -> switch (operation) {
                    case MCP_INITIALIZE -> reply(body, JSON.readTree("""
                            {"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fixture"}}
                            """));
                    case MCP_INITIALIZED -> new XiaohongshuLoginTransport.Reply(202, null, null, List.of());
                    case LOGIN_STATUS -> new XiaohongshuLoginTransport.Reply(200, "application/json",
                            """
                            {"success":true,"data":{"is_logged_in":true,"user_id":"fixture-user"}}
                            """, List.of());
                    case MCP_PUBLISH -> {
                        var params = JSON.readTree(body).path("params");
                        if (!"publish_content".equals(params.path("name").textValue())) {
                            throw new AssertionError("Unexpected channel tool");
                        }
                        var args = params.path("arguments");
                        var images = new ArrayList<byte[]>();
                        for (var path : args.path("images")) images.add(Files.readAllBytes(Path.of(path.textValue())));
                        submissions.add(new Submission(args.path("title").textValue(), args.path("content").textValue(), images));
                        if (timeoutAfterInvocation.getAsBoolean()) {
                            throw new java.net.SocketTimeoutException("synthetic timeout after tool invocation");
                        }
                        var result = JSON.createObjectNode();
                        result.putArray("content").addObject().put("type", "text").put("text",
                                "内容发布成功: &{Title:标题 Content:正文 Images:" + images.size() + " AtUsers:[] Status:发布完成}");
                        yield reply(body, result);
                    }
                    case MCP_LOGIN_QR -> throw new AssertionError("Unexpected login QR request");
                });
        port = new XiaohongshuPublicationPort("fixture", PLATFORM_USER, directory.toRealPath(), transport, approved,
                null, artifacts);
    }

    private static XiaohongshuLoginTransport.Reply reply(String request, com.fasterxml.jackson.databind.JsonNode result)
            throws IOException {
        var envelope = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", JSON.readTree(request).path("id").textValue());
        envelope.set("result", result);
        return new XiaohongshuLoginTransport.Reply(200, "application/json", envelope.toString(), List.of());
    }

    public VerifiedPublicationPort.Delivery port() {
        return port;
    }

    public List<Submission> submissions() {
        return List.copyOf(submissions);
    }

    public record Submission(String title, String body, List<byte[]> images) { }
}
