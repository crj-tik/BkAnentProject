package com.bkanent.marketing.imagelabel;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;

/** Creates a PNG for review from a known AI image; this is not provenance, content, or rights review. */
public final class AiImageLabelService {
    public static final int MAX_PNG_BYTES = 8 * 1024 * 1024;
    public static final int MAX_DIMENSION = 4096;
    public static final long MAX_PIXELS = 12_000_000;

    private static final String LABEL = "AI示意图";
    private static final int MIN_FONT_SIZE = 20;
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    private static final int IHDR = 0x49484452;
    private static final int IDAT = 0x49444154;
    private static final int IEND = 0x49454e44;
    private static final int ACTL = 0x6163544c;
    private static final int FCTL = 0x6663544c;
    private static final int FDAT = 0x66644154;
    private final Font trustedFont;

    /** Supply a physical font file from trusted deployment configuration, never from an image or a request. */
    public AiImageLabelService(Path trustedFontPath) throws IOException {
        if (trustedFontPath == null || !Files.isRegularFile(trustedFontPath)) {
            throw new IOException("Configured AI label font unavailable");
        }
        try (var input = Files.newInputStream(trustedFontPath)) {
            trustedFont = Font.createFont(Font.TRUETYPE_FONT, input);
        } catch (FontFormatException | IOException e) {
            throw new IOException("Configured AI label font unavailable", e);
        }
        var context = new FontRenderContext(null, true, false);
        var glyphs = trustedFont.deriveFont((float) MIN_FONT_SIZE).createGlyphVector(context, LABEL);
        if (trustedFont.canDisplayUpTo(LABEL) != -1 || glyphs.getNumGlyphs() != LABEL.length()) {
            throw new IOException("Configured font does not support the AI label");
        }
        for (int i = 0; i < glyphs.getNumGlyphs(); i++) {
            if (glyphs.getGlyphCode(i) == trustedFont.getMissingGlyphCode()
                    || glyphs.getGlyphPixelBounds(i, context, 0, 0).isEmpty()) {
                throw new IOException("Configured font cannot visibly render the AI label");
            }
        }
    }

    /** Render once, before preview. Freeze the returned digest with the revision and persist these exact bytes. */
    public LabeledPng label(byte[] sourcePng, String expectedSourceSha256) throws IOException {
        var source = checkedBytes(sourcePng, expectedSourceSha256);
        var image = decode(source);
        var labeled = new BufferedImage(image.getWidth(), image.getHeight(),
                image.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var graphics = labeled.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            graphics.drawImage(image, 0, 0, null);
            renderLabel(graphics, image.getWidth(), image.getHeight());
        } finally {
            graphics.dispose();
        }
        return new LabeledPng(encode(labeled));
    }

    /**
     * Return a defensive copy only if storage returned the exact PNG bound to a trusted reviewed digest.
     * A digest supplied by a caller is not proof of labeling; obtain it from the frozen review record.
     * This does not regenerate the label, inspect text on the image, or approve its use.
     */
    public byte[] verifyPersisted(byte[] persistedPng, String reviewedSha256) throws IOException {
        return checkedBytes(persistedPng, reviewedSha256);
    }

    private static byte[] checkedBytes(byte[] bytes, String expectedSha256) throws IOException {
        if (bytes == null || bytes.length > MAX_PNG_BYTES || bytes.length < 33) {
            throw new IOException("PNG byte length outside accepted limits");
        }
        if (expectedSha256 == null || !expectedSha256.matches("[a-f0-9]{64}")) {
            throw new IOException("Expected PNG SHA-256 required");
        }
        byte[] snapshot = bytes.clone();
        inspectPng(snapshot);
        if (!expectedSha256.equals(sha256(snapshot))) {
            throw new IOException("PNG SHA-256 does not match");
        }
        return snapshot;
    }

    private static void inspectPng(byte[] png) throws IOException {
        var header = ByteBuffer.wrap(png);
        if (Arrays.mismatch(PNG_SIGNATURE, 0, PNG_SIGNATURE.length, png, 0, PNG_SIGNATURE.length) != -1
                || header.getInt(8) != 13 || header.getInt(12) != IHDR) {
            throw new IOException("Expected PNG header");
        }
        int width = header.getInt(16);
        int height = header.getInt(20);
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION
                || (long) width * height > MAX_PIXELS) {
            throw new IOException("PNG dimensions outside accepted limits");
        }
        // ImageIO may decode despite a missing end chunk. Reject incomplete/animated inputs before pixel decode.
        var crc = new CRC32();
        boolean imageData = false;
        for (int offset = PNG_SIGNATURE.length; png.length - offset >= 12; ) {
            int length = header.getInt(offset);
            int type = header.getInt(offset + 4);
            if (length < 0 || length > png.length - offset - 12
                    || type == ACTL || type == FCTL || type == FDAT || (type == IHDR && offset != PNG_SIGNATURE.length)) {
                throw new IOException("Invalid or animated PNG");
            }
            int checksumOffset = offset + 8 + length;
            crc.reset();
            crc.update(png, offset + 4, 4 + length);
            if ((int) crc.getValue() != header.getInt(checksumOffset)) {
                throw new IOException("PNG chunk checksum does not match");
            }
            offset = checksumOffset + 4;
            if (type == IEND) {
                if (length == 0 && imageData && offset == png.length) return;
                break;
            }
            if (type == IDAT) imageData = true;
        }
        throw new IOException("Incomplete or invalid PNG");
    }

    private static BufferedImage decode(byte[] source) throws IOException {
        var readers = ImageIO.getImageReadersByFormatName("PNG");
        if (!readers.hasNext()) throw new IOException("PNG reader unavailable");
        var reader = readers.next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            reader.setInput(input, true, true);
            return reader.read(0);
        } catch (RuntimeException e) {
            throw new IOException("PNG decode failed", e);
        } finally {
            reader.dispose();
        }
    }

    private void renderLabel(Graphics2D graphics, int width, int height) throws IOException {
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        var context = graphics.getFontRenderContext();
        int size = Math.max(MIN_FONT_SIZE, Math.max(width, height) / 24);
        while (size >= MIN_FONT_SIZE) {
            var glyphs = trustedFont.deriveFont((float) size).createGlyphVector(context, LABEL);
            var bounds = glyphs.getPixelBounds(context, 0, 0);
            int padding = Math.max(4, size / 4);
            int badgeWidth = bounds.width + 2 * padding;
            int badgeHeight = bounds.height + 2 * padding;
            if (!bounds.isEmpty() && badgeWidth + 2 * padding <= width && badgeHeight + 2 * padding <= height) {
                int x = width - badgeWidth - padding;
                int y = height - badgeHeight - padding;
                graphics.setColor(Color.BLACK);
                graphics.fillRect(x, y, badgeWidth, badgeHeight);
                graphics.setComposite(AlphaComposite.SrcOver);
                graphics.setColor(Color.WHITE);
                graphics.drawGlyphVector(glyphs, x + padding - bounds.x, y + padding - bounds.y);
                return;
            }
            size--;
        }
        throw new IOException("PNG too small to visibly render the AI label");
    }

    private static byte[] encode(BufferedImage image) throws IOException {
        var writers = ImageIO.getImageWritersByFormatName("PNG");
        if (!writers.hasNext()) throw new IOException("PNG writer unavailable");
        var writer = writers.next();
        var buffer = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                requireCapacity(1);
                buffer.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                requireCapacity(length);
                buffer.write(bytes, offset, length);
            }

            private void requireCapacity(int length) throws IOException {
                if (length > MAX_PNG_BYTES - buffer.size()) throw new IOException("Labeled PNG exceeds byte limit");
            }
        })) {
            writer.setOutput(output);
            writer.write(image);
        } finally {
            writer.dispose();
        }
        byte[] bytes = buffer.toByteArray();
        inspectPng(bytes);
        return bytes;
    }

    private static String sha256(byte[] png) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK SHA-256 unavailable", e);
        }
    }

    public static final class LabeledPng {
        private final byte[] bytes;
        private final String sha256;

        private LabeledPng(byte[] bytes) {
            this.bytes = bytes;
            this.sha256 = AiImageLabelService.sha256(bytes);
        }

        public byte[] bytes() {
            return bytes.clone();
        }

        public String sha256() {
            return sha256;
        }
    }
}
