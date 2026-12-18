package com.easyshell.server.ai.attachment;

import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Single-shot entry point for untrusted PDF parsing. The server starts this class in a
 * short-lived child JVM with a bounded heap, an empty environment, a private working
 * directory and no application context, then kills it when the parse deadline expires.
 *
 * <p>The child is not a full security boundary by itself: Java cannot disable networking
 * for a process. Deployments keep outbound access away from the server JVM through the
 * container/OS network policy; this worker additionally never receives credentials and
 * only opens files named in its per-job directory.</p>
 */
public final class AttachmentParseWorker {
    static final int EXIT_OK = 0;
    static final int EXIT_BAD_ARGUMENTS = 2;
    static final int EXIT_ENCRYPTED = 3;
    static final int EXIT_FAILED = 4;

    private static final long MIXED_MEMORY_BYTES = 32L * 1024 * 1024;
    static final String TEXT_COVERAGE = "coverage.txt";

    private AttachmentParseWorker() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (InvalidPasswordException encrypted) {
            code = EXIT_ENCRYPTED;
        } catch (Throwable failure) {
            // Never echo document content or a parser message to stderr; the parent only
            // needs the exit status and keeps user material out of logs.
            code = EXIT_FAILED;
        }
        System.exit(code);
    }

    private static int run(String[] args) throws IOException {
        if (args.length == 5 && "text".equals(args[0])) return extractText(args);
        if (args.length == 8 && "render".equals(args[0])) return renderPages(args);
        return EXIT_BAD_ARGUMENTS;
    }

    /** text input.pdf maxPages maxChars output.txt */
    private static int extractText(String[] args) throws IOException {
        Path input = resolve(args[1]);
        int maxPages = positiveInt(args[2], 1);
        int maxChars = positiveInt(args[3], 1);
        Path output = resolve(args[4]);

        try (PDDocument document = PDDocument.load(input.toFile(), MemoryUsageSetting.setupMixed(MIXED_MEMORY_BYTES))) {
            if (document.isEncrypted()) return EXIT_ENCRYPTED;
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            int totalPages = document.getNumberOfPages();
            int pages = Math.min(totalPages, maxPages);
            int textPages = 0;
            boolean charLimited = false;
            StringBuilder text = new StringBuilder();
            while (textPages < pages) {
                int page = textPages + 1;
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String body = stripper.getText(document).replace("\u0000", "");
                textPages++;
                int remaining = maxChars - text.length();
                if (body.length() > remaining) {
                    if (Character.isHighSurrogate(body.charAt(remaining - 1))) remaining--;
                    text.append(body, 0, remaining);
                    charLimited = true;
                    break;
                }
                text.append(body);
                if (text.length() == maxChars) {
                    charLimited = textPages < pages;
                    break;
                }
            }
            Files.writeString(output, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            Files.writeString(resolve(TEXT_COVERAGE), textPages + "\n" + totalPages + "\n" + (charLimited ? 1 : 0),
                    StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        }
        return EXIT_OK;
    }

    /** render input.pdf maxPages maxPagePixels maxTotalPixels maxDpi minDpi manifest.txt */
    private static int renderPages(String[] args) throws IOException {
        Path input = resolve(args[1]);
        int maxPages = Math.max(0, parseInt(args[2], 0));
        long maxPagePixels = Math.max(1, parseLong(args[3], 1));
        long maxTotalPixels = Math.max(1, parseLong(args[4], 1));
        int maxDpi = Math.max(1, parseInt(args[5], 110));
        int minDpi = Math.max(1, parseInt(args[6], 36));
        if (minDpi > maxDpi) minDpi = maxDpi;
        Path manifest = resolve(args[7]);

        StringBuilder rendered = new StringBuilder();
        try (PDDocument document = PDDocument.load(input.toFile(), MemoryUsageSetting.setupMixed(MIXED_MEMORY_BYTES))) {
            if (document.isEncrypted()) return EXIT_ENCRYPTED;
            PDFRenderer renderer = new PDFRenderer(document);
            int pages = Math.min(document.getNumberOfPages(), maxPages);
            long totalPixels = 0;
            for (int page = 0; page < pages; page++) {
                try {
                    PDPage pdfPage = document.getPage(page);
                    PDRectangle box = pdfPage.getCropBox();
                    double widthPt = Math.abs(box.getWidth());
                    double heightPt = Math.abs(box.getHeight());
                    if (widthPt <= 0 || heightPt <= 0) continue;

                    int dpi = maxDpi;
                    long pixels = pixelsAt(widthPt, heightPt, dpi);
                    if (pixels > maxPagePixels) {
                        double scale = Math.sqrt((double) maxPagePixels / (double) pixels);
                        dpi = Math.max(minDpi, (int) Math.floor(maxDpi * scale));
                        pixels = pixelsAt(widthPt, heightPt, dpi);
                        if (pixels > maxPagePixels) continue;
                    }
                    if (pixels > maxTotalPixels - totalPixels) break;

                    BufferedImage image = renderer.renderImageWithDPI(page, dpi);
                    totalPixels += (long) image.getWidth() * image.getHeight();
                    int pageNumber = page + 1;
                    Path png = resolve("page-" + pageNumber + ".png");
                    try (OutputStream output = Files.newOutputStream(png, StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        if (!ImageIO.write(image, "png", output)) continue;
                    }
                    rendered.append(pageNumber).append('\n');
                } catch (IOException | RuntimeException unrenderablePage) {
                    // A single malformed page must not discard pages already rendered.
                }
            }
        }
        Files.writeString(manifest, rendered.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        return EXIT_OK;
    }

    private static long pixelsAt(double widthPt, double heightPt, int dpi) {
        double width = Math.ceil(widthPt * dpi / 72.0);
        double height = Math.ceil(heightPt * dpi / 72.0);
        double pixels = width * height;
        return pixels >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) pixels;
    }

    /**
     * All worker arguments are relative names created by the parent in this process's
     * working directory. Refuse anything that escapes it.
     */
    private static Path resolve(String name) throws IOException {
        Path workingDirectory = Path.of(System.getProperty("user.dir")).toRealPath();
        Path resolved = workingDirectory.resolve(name).normalize();
        if (!resolved.startsWith(workingDirectory) || resolved.getParent() == null
                || !resolved.getParent().equals(workingDirectory)) {
            throw new IOException("Invalid worker path");
        }
        return resolved;
    }

    private static int positiveInt(String value, int fallback) {
        return Math.max(1, parseInt(value, fallback));
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }
}
