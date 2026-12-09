package com.bkanent.marketing.draft;

import com.bkanent.marketing.imagelabel.AiImageLabelService;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Synthetic source bytes only; review rendering, freezing and reads are production implementations. */
public final class LocalJourneyReviewedImages {
    private final byte[] source;
    private final String hash;
    private final AiImageLabelService labeler;

    public LocalJourneyReviewedImages() throws Exception {
        try (var output = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(640, 400, BufferedImage.TYPE_INT_RGB), "png", output);
            source = output.toByteArray();
        }
        hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
        labeler = new AiImageLabelService(Path.of(getClass().getResource("/imagelabel/MarketingLabelFixture.ttf").toURI()));
    }

    public String hash() { return hash; }

    public byte[] original() { return source.clone(); }

    public ReviewedImageArtifacts withObjectSource(JdbcTemplate jdbc, TestObjectSource reader) {
        return new ReviewedImageArtifacts(jdbc, reader::read, labeler);
    }

    @FunctionalInterface
    public interface TestObjectSource {
        byte[] read(String key) throws IOException;
    }

    public ReviewedImageArtifacts artifacts(JdbcTemplate jdbc,
            org.springframework.beans.factory.ObjectProvider<DraftImageLibraryService> library) {
        return new ReviewedImageArtifacts(jdbc, key -> {
            if (key.endsWith("/v1.png")) return source.clone();
            throw new IOException("Unexpected local fixture image revision");
        }, labeler, library);
    }
}
