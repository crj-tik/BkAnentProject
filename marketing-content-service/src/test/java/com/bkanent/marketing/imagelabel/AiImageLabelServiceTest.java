package com.bkanent.marketing.imagelabel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class AiImageLabelServiceTest {
    @TempDir
    Path temp;
    private Path trustedFont;
    private AiImageLabelService labels;

    @BeforeEach
    void configureTrustedFixtureFont() throws Exception {
        // Original test-only TrueType outlines; no system font fallback, downloaded files, or commercial font.
        trustedFont = fontFixture("MarketingLabelFixture.ttf");
        labels = new AiImageLabelService(trustedFont);
    }

    @Test
    void paintsTheExactLabelIntoEachPngAndPreservesPixelsOutsideItsBadge() throws Exception {
        assertLabeledPixels(320, 180, new Color(31, 94, 147, 0), BufferedImage.TYPE_INT_ARGB);
        assertLabeledPixels(540, 240, new Color(193, 63, 44), BufferedImage.TYPE_INT_RGB);
    }

    @Test
    void reviewAndPublicationCanReuseTheIdenticalPersistedBytesAndTrustedDigest() throws Exception {
        byte[] original = png(320, 180, Color.BLUE, BufferedImage.TYPE_INT_RGB);
        String originalSha = digest(original);
        var labeled = labels.label(original, originalSha);
        original[0] = 0;
        byte[] newBytes = labeled.bytes();
        String reviewedSha = labeled.sha256();
        assertNotEquals(originalSha, reviewedSha);
        assertEquals(digest(newBytes), reviewedSha);

        var stored = Files.write(temp.resolve(reviewedSha + ".png"), newBytes);
        newBytes[0] = 0; // A caller cannot mutate the result's backing bytes.
        byte[] storedBytes = Files.readAllBytes(stored);
        byte[] reviewPreview = labels.verifyPersisted(storedBytes, reviewedSha);
        byte[] publication = labels.verifyPersisted(Files.readAllBytes(stored), reviewedSha);
        assertArrayEquals(labeled.bytes(), reviewPreview);
        assertArrayEquals(reviewPreview, publication);
        storedBytes[0] = 0;
        assertArrayEquals(labeled.bytes(), reviewPreview);
        reviewPreview[0] = 0;
        assertArrayEquals(labeled.bytes(), publication);
        assertThrows(IOException.class, () -> labels.verifyPersisted(Files.readAllBytes(stored), originalSha));
        Files.write(stored, png(320, 180, Color.RED, BufferedImage.TYPE_INT_RGB));
        assertThrows(IOException.class, () -> labels.verifyPersisted(Files.readAllBytes(stored), reviewedSha));
    }

    @Test
    void configuredFontIsRequiredAndCannotFallBackToInstalledFonts() throws Exception {
        assertThrows(IOException.class, () -> new AiImageLabelService(null));
        assertThrows(IOException.class, () -> new AiImageLabelService(temp.resolve("missing.ttf")));
        Path invalid = Files.writeString(temp.resolve("invalid.ttf"), "not a font");
        assertThrows(IOException.class, () -> new AiImageLabelService(invalid));
        Path latinOnly = fontFixture("MarketingLatinOnlyFixture.ttf");
        assertThrows(IOException.class, () -> new AiImageLabelService(latinOnly));
    }

    @Test
    void rejectsOversizedBytesAndOutOfBoundsDimensionsBeforeDecode() throws Exception {
        byte[] tooManyBytes = new byte[AiImageLabelService.MAX_PNG_BYTES + 1];
        assertRejected(tooManyBytes, "PNG byte length");
        byte[] normal = png(320, 180, Color.BLUE, BufferedImage.TYPE_INT_RGB);
        // No oversized raster is allocated: only change dimensions in a small structurally valid fixture.
        assertRejected(withDimensions(normal, AiImageLabelService.MAX_DIMENSION + 1, 180), "PNG dimensions");
        assertRejected(withDimensions(normal, 320, AiImageLabelService.MAX_DIMENSION + 1), "PNG dimensions");
        assertRejected(withDimensions(normal, 4000, 4000), "PNG dimensions");
        assertRejected(withDimensions(normal, Integer.MAX_VALUE, Integer.MAX_VALUE), "PNG dimensions");
        assertRejected(withDimensions(normal, 0, 180), "PNG dimensions");
    }

    @Test
    void failsClosedOnMalformedPngOrIfNoVisibleBadgeFits() throws Exception {
        assertRejected(new byte[50], "Expected PNG header");
        byte[] normal = png(320, 180, Color.BLUE, BufferedImage.TYPE_INT_RGB);
        assertRejected(Arrays.copyOf(normal, normal.length - 12), "Incomplete or invalid PNG");
        byte[] trailing = Arrays.copyOf(normal, normal.length + 1);
        assertRejected(trailing, "Incomplete or invalid PNG");
        byte[] badCrc = normal.clone();
        badCrc[32] ^= 1;
        assertRejected(badCrc, "PNG chunk checksum");
        byte[] animated = ByteBuffer.allocate(normal.length + 20)
                .put(normal, 0, 33).putInt(8).putInt(0x6163544c).putInt(1).putInt(0).putInt(0)
                .put(normal, 33, normal.length - 33).array();
        fixCrc(animated, 33);
        assertRejected(animated, "Invalid or animated PNG");
        byte[] badDeflate = normal.clone();
        badDeflate[41] = 0;
        fixCrc(badDeflate, 33);
        assertThrows(IOException.class, () -> labels.label(badDeflate, digest(badDeflate)));
        assertRejected(png(48, 16, Color.BLUE, BufferedImage.TYPE_INT_RGB), "PNG too small");
    }

    @Test
    void rejectsDifferentOrMissingExpectedSourceDigest() throws Exception {
        byte[] source = png(320, 180, Color.BLUE, BufferedImage.TYPE_INT_RGB);
        assertThrows(IOException.class, () -> labels.label(source, "0".repeat(64)));
        assertThrows(IOException.class, () -> labels.label(source, null));
    }

    private void assertLabeledPixels(int width, int height, Color background, int imageType) throws Exception {
        byte[] original = png(width, height, background, imageType);
        var rendered = labels.label(original, digest(original));
        var output = ImageIO.read(new ByteArrayInputStream(rendered.bytes()));
        assertEquals(width, output.getWidth());
        assertEquals(height, output.getHeight());
        assertEquals(background.getRGB(), output.getRGB(0, 0));
        assertEquals(background.getRGB(), output.getRGB(width - 1, height - 1));

        // Reproduce the literal text on a separate raster and match every pixel of each visible glyph.
        // Merely adding PNG metadata, printing ASCII, or substituting missing glyph boxes cannot pass.
        var reference = new BufferedImage(180, 64, BufferedImage.TYPE_INT_RGB);
        Font font;
        try (var stream = Files.newInputStream(trustedFont)) {
            font = Font.createFont(Font.TRUETYPE_FONT, stream);
        }
        var graphics = reference.createGraphics();
        java.awt.Rectangle ink;
        try {
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setFont(font.deriveFont((float) Math.max(20, Math.max(width, height) / 24)));
            graphics.setColor(Color.WHITE);
            graphics.drawString("AI示意图", 5, 40);
            ink = graphics.getFont().createGlyphVector(graphics.getFontRenderContext(), "AI示意图")
                    .getPixelBounds(graphics.getFontRenderContext(), 5, 40);
        } finally {
            graphics.dispose();
        }
        int padding = Math.max(4, Math.max(20, Math.max(width, height) / 24) / 4);
        int left = width - ink.width - 2 * padding;
        int top = height - ink.height - 2 * padding;
        assertEquals(Color.BLACK.getRGB(), output.getRGB(left - 1, top - 1));
        assertArrayEquals(reference.getRGB(ink.x, ink.y, ink.width, ink.height, null, 0, ink.width),
                output.getRGB(left, top, ink.width, ink.height, null, 0, ink.width));
    }

    private void assertRejected(byte[] bytes, String messagePrefix) throws Exception {
        String expected = digest(bytes);
        assertTrue(assertThrows(IOException.class, () -> labels.label(bytes, expected))
                .getMessage().startsWith(messagePrefix));
    }

    private Path fontFixture(String name) throws IOException {
        try (var stream = getClass().getResourceAsStream("/imagelabel/" + name)) {
            assertNotNull(stream);
            var destination = temp.resolve(name);
            Files.copy(stream, destination);
            return destination;
        }
    }

    private static byte[] png(int width, int height, Color background, int imageType) throws IOException {
        var raster = new BufferedImage(width, height, imageType);
        var graphics = raster.createGraphics();
        try {
            graphics.setComposite(java.awt.AlphaComposite.Src);
            graphics.setColor(background);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(raster, "PNG", out));
        return out.toByteArray();
    }

    private static byte[] withDimensions(byte[] source, int width, int height) {
        var png = source.clone();
        ByteBuffer.wrap(png).putInt(16, width).putInt(20, height);
        fixCrc(png, 8);
        return png;
    }

    private static void fixCrc(byte[] png, int chunk) {
        var reader = ByteBuffer.wrap(png);
        var length = reader.getInt(chunk);
        var crc = new CRC32();
        crc.update(png, chunk + 4, 4 + length);
        reader.putInt(chunk + 8 + length, (int) crc.getValue());
    }

    private static String digest(byte[] png) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
    }
}
