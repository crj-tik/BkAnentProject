package com.bkanent.marketing.campaign.xiaohongshu;

import com.bkanent.marketing.campaign.ApprovedPublicationContent;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.PublicationLoginQrStore;
import com.bkanent.marketing.campaign.VerifiedPublicationPort;
import com.bkanent.marketing.draft.AiImageClaims;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;

/** Explicitly provisioned one-account adapter; no user-provided path or URL can reach the channel. */
final class XiaohongshuPublicationPort implements VerifiedPublicationPort.Delivery {
    private static final int MAX_IMAGES = 9;
    private final String endpointKey;
    private final String platformId;
    private final ReviewedImageArtifacts artifacts;
    private final Path sharedStaging;
    private final XiaohongshuLoginTransport channelClient;
    private final ApprovedPublicationContent approved;
    private final PublicationLoginQrStore codes;

    XiaohongshuPublicationPort(String endpointKey, String platformId, Path sharedStaging,
                              XiaohongshuLoginTransport channelClient, ApprovedPublicationContent approved,
                              PublicationLoginQrStore codes, ReviewedImageArtifacts artifacts) throws IOException {
        if (endpointKey == null || !endpointKey.matches("[A-Za-z0-9_-]{1,64}") || platformId == null
                || !platformId.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid channel binding");
        this.endpointKey = endpointKey;
        this.platformId = platformId;
        this.artifacts = artifacts;
        this.sharedStaging = privateDirectory(sharedStaging);
        this.channelClient = channelClient;
        this.approved = approved;
        this.codes = codes;
    }

    private static Path privateDirectory(Path input) throws IOException {
        if (!input.isAbsolute() || !input.normalize().equals(input) || !input.toRealPath().equals(input)
                || !Files.isDirectory(input, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(input, LinkOption.NOFOLLOW_LINKS)
                .equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IllegalArgumentException("Publication directories require dedicated owner-only access");
        }
        return input;
    }

    private boolean matches(DepartmentPublicationAuthority.Channel channel) {
        return channel != null && channel.active() && endpointKey.equals(channel.endpointKey())
                && platformId.equals(channel.externalUserId());
    }

    @Override
    public PreparedContent resolveApprovedContent(JsonNode ref, DepartmentPublicationAuthority.Channel channel) {
        if (!matches(channel)) return null;
        var content = approved.find(ref, channel);
        if (content == null || content.uses().isEmpty() || content.uses().size() > MAX_IMAGES) return null;
        if (!isDeliverable(content)) return null;
        return content;
    }

    private static ImageRef imageRef(DepartmentPublicationAuthority.Use use) {
        return new ImageRef(java.util.UUID.fromString(use.imageUuid()), use.imageVersion(), use.imageHash());
    }

    private boolean isDeliverable(PreparedContent content) {
        var draft = content.approvedDraft().path("draft");
        var ref = draft.path("ref");
        // Already-approved drafts can predate the current AI copy rule. Keep history, but do not deliver it.
        return !AiImageClaims.misrepresents(draft)
                && artifacts.matchesManifest(ref.path("contentId").textValue(), ref.path("revision").longValue(), draft)
                && allCurrent(content);
    }

    private boolean allCurrent(PreparedContent content) {
        return content.uses().stream().sorted(java.util.Comparator.comparing(DepartmentPublicationAuthority.Use::imageUuid))
                .allMatch(this::isCurrent);
    }

    private boolean isCurrent(DepartmentPublicationAuthority.Use use) {
        return artifacts.isCurrent(imageRef(use));
    }

    @Override
    public LoginState login(DepartmentPublicationAuthority.Channel channel) {
        if (!matches(channel)) return LoginState.UNVERIFIED;
        return switch (channelClient.checkLoginStatus()) {
            case MATCHED -> LoginState.READY;
            case LOGGED_OUT -> LoginState.SIGNED_OUT;
            default -> LoginState.UNVERIFIED;
        };
    }

    @Override
    public LoginReference loginReference(DepartmentPublicationAuthority.Channel channel, long actorId, long expiresMs) {
        if (!matches(channel)) return null;
        var reference = new LoginReference[1];
        return channelClient.acquireLoginQr((expires, png) -> reference[0] = codes.register(channel, actorId, expires, expiresMs, png))
                ? reference[0] : null;
    }

    @Override
    public byte[] preview(DepartmentPublicationAuthority.Channel channel, DepartmentPublicationAuthority.Use use) {
        return matches(channel) ? approvedBytes(use) : null;
    }

    private byte[] approvedBytes(DepartmentPublicationAuthority.Use use) {
        return isCurrent(use) ? artifacts.read(use.contentId(), use.contentRevision(), imageRef(use)) : null;
    }

    @Override
    public DeliveryResult publish(DepartmentPublicationAuthority.Channel channel, PreparedContent content, Instant deadline) {
        if (!matches(channel) || content.uses().isEmpty() || content.uses().size() > MAX_IMAGES) {
            return new DeliveryResult(DeliveryStatus.FAILED, null);
        }
        Path operation = null;
        var staged = new ArrayList<Path>();
        try {
            var draft = content.approvedDraft().path("draft");
            if (!isDeliverable(content)) return new DeliveryResult(DeliveryStatus.FAILED, null);
            operation = Files.createTempDirectory(sharedStaging, "publication-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            for (var use : content.uses()) {
                if (!Instant.now().isBefore(deadline)) return new DeliveryResult(DeliveryStatus.FAILED, null);
                var bytes = approvedBytes(use);
                if (bytes == null) return new DeliveryResult(DeliveryStatus.FAILED, null);
                var target = operation.resolve(staged.size() + ".png");
                Files.createFile(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                staged.add(target);
                Files.write(target, bytes, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--------"));
            }
            return new DeliveryResult(channelClient.publish(draft.path("title").textValue(), draft.path("body").textValue(),
                    staged.stream().map(Path::toString).toList(), deadline, () -> allCurrent(content)), null);
        } catch (IOException | RuntimeException unavailable) {
            return new DeliveryResult(DeliveryStatus.FAILED, null);
        } finally {
            cleanup(operation, staged);
        }
    }

    private static void cleanup(Path operation, Iterable<Path> staged) {
        for (Path file : staged) remove(file);
        remove(operation);
    }

    private static void remove(Path path) {
        try { if (path != null) Files.deleteIfExists(path); }
        catch (IOException ignored) { /* A private staging directory is not exposed in errors. */ }
    }
}
