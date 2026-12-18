package com.easyshell.server.ai.attachment;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/**
 * Runs untrusted PDF text extraction and page rendering in a short-lived child JVM.
 *
 * <p>The child is started with a bounded heap, a cleared environment (no database or
 * application secrets), a private job directory as its working directory and tmpdir,
 * and only relative file names as arguments. The whole job directory is removed after
 * every attempt. A deadline expires with {@link Process#destroyForcibly()}; the caller
 * only resumes after the process has actually exited, so the parse concurrency permit
 * can be released safely.</p>
 *
 * <p>Java cannot disable networking inside a child JVM. Network isolation must be
 * provided by the deployment (container / network namespace / egress policy); this
 * class only removes credentials and local data from the child's reach.</p>
 */
@Component
public class AttachmentParseProcess {
    private static final Logger log = LoggerFactory.getLogger(AttachmentParseProcess.class);
    private static final String DEFAULT_HEAP = "256m";
    private static final long MAX_MANIFEST_BYTES = 64L * 1024;
    private static final String BOOT_LAUNCHER = "org.springframework.boot.loader.launch.PropertiesLauncher";

    public enum Status { OK, TIMEOUT, ENCRYPTED, FAILED, OUTPUT_TOO_LARGE }

    public record Text(String text, Status status, Integer textPages, Integer totalPages, boolean charLimited) {
        static Text failed(Status status) { return new Text(null, status, null, null, false); }
    }

    public record Page(int number, byte[] png) {}

    public record Render(List<Page> pages, Status status) {
        static Render failed(Status status) { return new Render(List.of(), status); }
    }

    /**
     * Test seam: the Spring constructor builds this from configuration. Tests point
     * {@code workerMain} at a fixture to exercise timeout/exit/output handling without
     * a real PDF.
     */
    public record Settings(String javaExecutable, String heap, String classpath, String workerMain,
                           Path jobRoot, long maxTextOutputBytes, long maxRenderOutputBytes,
                           long maxPageOutputBytes) {}

    private record Run(int exitCode, boolean timedOut) {}

    private final Settings settings;
    private final Set<Process> activeProcesses = ConcurrentHashMap.newKeySet();

    @org.springframework.beans.factory.annotation.Autowired
    public AttachmentParseProcess(
            @Value("${easyshell.ai.attachments.worker-java:}") String javaExecutable,
            @Value("${easyshell.ai.attachments.worker-heap:256m}") String heap,
            @Value("${easyshell.ai.attachments.worker-directory:}") String directory,
            @Value("${easyshell.ai.attachments.worker-max-text-output-bytes:2097152}") long maxTextOutputBytes,
            @Value("${easyshell.ai.attachments.worker-max-render-output-bytes:67108864}") long maxRenderOutputBytes,
            @Value("${easyshell.ai.attachments.worker-max-page-output-bytes:25165824}") long maxPageOutputBytes) {
        this(new Settings(resolveJavaExecutable(javaExecutable), normalizeHeap(heap),
                System.getProperty("java.class.path"), AttachmentParseWorker.class.getName(),
                resolveJobRoot(directory), Math.max(1, maxTextOutputBytes), Math.max(1, maxRenderOutputBytes),
                Math.max(1, maxPageOutputBytes)));
    }

    AttachmentParseProcess(Settings settings) {
        this.settings = new Settings(settings.javaExecutable(), settings.heap(),
                absoluteClasspath(settings.classpath()), settings.workerMain(),
                settings.jobRoot().toAbsolutePath().normalize(),
                settings.maxTextOutputBytes(), settings.maxRenderOutputBytes(), settings.maxPageOutputBytes());
    }

    public Text extractText(InputStream pdf, long maxInputBytes, int maxPages, int maxChars, long timeoutMs) {
        Path job = null;
        try {
            job = prepare(pdf, maxInputBytes);
            Run run = run(job, List.of("text", "input.pdf", Integer.toString(Math.max(1, maxPages)),
                    Integer.toString(Math.max(1, maxChars)), "text.txt"), timeoutMs);
            Status status = status(run);
            if (status != Status.OK) return Text.failed(status);

            Path output = job.resolve("text.txt");
            if (!isRegularFile(output)) return Text.failed(Status.FAILED);
            long size = Files.size(output);
            if (size > settings.maxTextOutputBytes()) return Text.failed(Status.OUTPUT_TOO_LARGE);
            Path coverage = job.resolve(AttachmentParseWorker.TEXT_COVERAGE);
            if (!isRegularFile(coverage) || Files.size(coverage) > 32) return Text.failed(Status.FAILED);
            var fields = Files.readAllLines(coverage, StandardCharsets.US_ASCII);
            if (fields.size() != 3) return Text.failed(Status.FAILED);
            int pages = Integer.parseInt(fields.get(0));
            int total = Integer.parseInt(fields.get(1));
            boolean limited = "1".equals(fields.get(2));
            int expected = Math.min(Math.max(1, maxPages), total);
            if ((!limited && !"0".equals(fields.get(2))) || pages < 0 || pages > expected
                    || (pages == 0 && (limited || total != 0 || size != 0))
                    || (!limited && pages != expected)) return Text.failed(Status.FAILED);
            String text = Files.readString(output, StandardCharsets.UTF_8);
            int limit = Math.max(1, maxChars);
            if (text.length() > limit) return Text.failed(Status.OUTPUT_TOO_LARGE);
            if (limited && text.length() < limit - 1) return Text.failed(Status.FAILED);
            return new Text(text, Status.OK, pages, total, limited);
        } catch (IOException | RuntimeException unavailable) {
            return Text.failed(Status.FAILED);
        } finally {
            deleteTree(job);
        }
    }

    public Render render(InputStream pdf, long maxInputBytes, int maxPages, long maxPagePixels,
                         long maxTotalPixels, int maxDpi, int minDpi, long timeoutMs) {
        Path job = null;
        try {
            job = prepare(pdf, maxInputBytes);
            Run run = run(job, List.of("render", "input.pdf", Integer.toString(Math.max(0, maxPages)),
                    Long.toString(Math.max(1, maxPagePixels)), Long.toString(Math.max(1, maxTotalPixels)),
                    Integer.toString(Math.max(1, maxDpi)), Integer.toString(Math.max(1, minDpi)),
                    "manifest.txt"), timeoutMs);
            Status status = status(run);
            if (status != Status.OK) return Render.failed(status);

            Path manifest = job.resolve("manifest.txt");
            if (!isRegularFile(manifest)) return Render.failed(Status.FAILED);
            if (Files.size(manifest) > MAX_MANIFEST_BYTES) return Render.failed(Status.OUTPUT_TOO_LARGE);
            List<String> lines = Files.readAllLines(manifest, StandardCharsets.UTF_8);
            if (lines.size() > Math.max(0, maxPages)) return Render.failed(Status.OUTPUT_TOO_LARGE);

            List<Page> pages = new ArrayList<>(lines.size());
            long totalBytes = 0;
            for (String line : lines) {
                int number;
                try {
                    number = Integer.parseInt(line.strip());
                } catch (NumberFormatException invalid) {
                    return Render.failed(Status.OUTPUT_TOO_LARGE);
                }
                if (number < 1) return Render.failed(Status.OUTPUT_TOO_LARGE);
                Path png = job.resolve("page-" + number + ".png");
                if (!isRegularFile(png)) return Render.failed(Status.FAILED);
                long size = Files.size(png);
                if (size < 1 || size > settings.maxPageOutputBytes()
                        || size > settings.maxRenderOutputBytes() - totalBytes) {
                    return Render.failed(Status.OUTPUT_TOO_LARGE);
                }
                byte[] bytes = Files.readAllBytes(png);
                totalBytes += bytes.length;
                pages.add(new Page(number, bytes));
            }
            return new Render(List.copyOf(pages), Status.OK);
        } catch (IOException | RuntimeException unavailable) {
            return Render.failed(Status.FAILED);
        } finally {
            deleteTree(job);
        }
    }

    private Path prepare(InputStream pdf, long maxInputBytes) throws IOException {
        Files.createDirectories(settings.jobRoot());
        Path job = Files.createTempDirectory(settings.jobRoot(), "parse-");
        Path input = job.resolve("input.pdf");
        long limit = Math.max(1, maxInputBytes);
        long total = 0;
        try (OutputStream output = Files.newOutputStream(input, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = pdf.read(buffer)) >= 0) {
                if (read == 0) continue;
                total += read;
                if (total > limit) throw new IOException("Attachment exceeds the parse budget");
                output.write(buffer, 0, read);
            }
        } catch (IOException | RuntimeException failure) {
            deleteTree(job);
            throw failure;
        }
        if (total < 1) {
            deleteTree(job);
            throw new IOException("Empty attachment");
        }
        return job;
    }

    /** Returns only after the worker exited; on timeout it is killed first. */
    private Run run(Path job, List<String> arguments, long timeoutMs) throws IOException {
        List<String> command = command(job, arguments);
        ProcessBuilder builder = new ProcessBuilder(command).directory(job.toFile());
        // The child gets no inherited credentials, proxy variables or application config.
        builder.environment().clear();
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        // Parser diagnostics are untrusted material too; the exit status is all we need.
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        activeProcesses.add(process);
        boolean timedOut = false;
        boolean interrupted = false;
        try {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // stdin is unused; closing it also prevents the child from waiting on input.
            }
            try {
                timedOut = !process.waitFor(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException interruptedWhileWaiting) {
                timedOut = true;
                interrupted = true;
            }
            if (timedOut) {
                killAndAwait(process);
                log.warn("Attachment parse worker timed out after {} ms and was killed", Math.max(1, timeoutMs));
            }
            int exitCode = process.isAlive() ? -1 : process.exitValue();
            if (!timedOut && exitCode != AttachmentParseWorker.EXIT_OK
                    && exitCode != AttachmentParseWorker.EXIT_ENCRYPTED) {
                log.warn("Attachment parse worker exited with code {}", exitCode);
            }
            return new Run(exitCode, timedOut);
        } finally {
            activeProcesses.remove(process);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private List<String> command(Path job, List<String> arguments) {
        List<String> command = new ArrayList<>();
        command.add(settings.javaExecutable());
        command.add("-Xmx" + settings.heap());
        command.add("-Xss512k");
        command.add("-XX:MaxMetaspaceSize=96m");
        command.add("-XX:MaxDirectMemorySize=64m");
        command.add("-XX:ActiveProcessorCount=1");
        command.add("-XX:+UseSerialGC");
        command.add("-XX:+ExitOnOutOfMemoryError");
        command.add("-Djava.awt.headless=true");
        command.add("-Djava.io.tmpdir=" + job);
        command.add("-Duser.home=" + job);
        command.add("-Duser.dir=" + job);
        command.add("-Dfile.encoding=UTF-8");
        String classpath = settings.classpath();
        if (isExecutableArchive(classpath)) {
            // In a Spring Boot fat jar the worker class lives under BOOT-INF/classes and
            // the dependencies under BOOT-INF/lib; PropertiesLauncher exposes both.
            command.add("-Dloader.main=" + settings.workerMain());
            command.add("-cp");
            command.add(classpath);
            command.add(BOOT_LAUNCHER);
        } else {
            command.add("-cp");
            command.add(classpath);
            command.add(settings.workerMain());
        }
        command.addAll(arguments);
        return command;
    }

    private static boolean isExecutableArchive(String classpath) {
        if (classpath == null || classpath.isBlank()) return false;
        for (String entry : classpath.split(java.io.File.pathSeparator, -1)) {
            if (!entry.endsWith(".jar")) continue;
            Path archive = Path.of(entry);
            if (!Files.isRegularFile(archive)) continue;
            try (JarFile jar = new JarFile(archive.toFile())) {
                if (jar.getEntry("BOOT-INF/classes/"
                        + AttachmentParseWorker.class.getName().replace('.', '/') + ".class") != null
                        && jar.getEntry(BOOT_LAUNCHER.replace('.', '/') + ".class") != null) {
                    return true;
                }
            } catch (IOException | RuntimeException unavailable) {
                // Not an executable archive; keep looking or fall back to a plain classpath.
            }
        }
        return false;
    }

    private static Status status(Run run) {
        if (run.timedOut()) return Status.TIMEOUT;
        if (run.exitCode() == AttachmentParseWorker.EXIT_OK) return Status.OK;
        if (run.exitCode() == AttachmentParseWorker.EXIT_ENCRYPTED) return Status.ENCRYPTED;
        return Status.FAILED;
    }

    /** Forcibly terminates the worker and its descendants, then waits for actual exit. */
    private static void killAndAwait(Process process) {
        if (process == null) return;
        try {
            process.descendants().forEach(handle -> {
                try {
                    handle.destroyForcibly();
                } catch (RuntimeException ignored) {
                    // The descendant may have exited between enumeration and the signal.
                }
            });
        } catch (RuntimeException ignored) {
            // Process already gone.
        }
        process.destroyForcibly();
        boolean interrupted = false;
        while (process.isAlive()) {
            try {
                process.waitFor();
            } catch (InterruptedException interruptedWhileWaiting) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static boolean isRegularFile(Path path) {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static void deleteTree(Path root) {
        if (root == null) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Job files are unreferenced after the attempt; a leftover is harmless.
                }
            });
        } catch (IOException ignored) {
            // The job root may already be gone.
        }
    }

    private static String resolveJavaExecutable(String configured) {
        if (configured != null && !configured.isBlank()) return configured;
        String binary = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home", ""), "bin", binary);
        if (Files.isExecutable(java)) return java.toString();
        return ProcessHandle.current().info().command().orElse(binary);
    }

    /** The child changes working directory, so a relative classpath would stop resolving. */
    private static String absoluteClasspath(String classpath) {
        if (classpath == null || classpath.isBlank()) return classpath;
        String[] entries = classpath.split(java.io.File.pathSeparator, -1);
        StringBuilder absolute = new StringBuilder();
        for (String entry : entries) {
            if (absolute.length() > 0) absolute.append(java.io.File.pathSeparatorChar);
            String value = entry.isEmpty() ? "." : entry;
            absolute.append(Path.of(value).toAbsolutePath().normalize());
        }
        return absolute.toString();
    }

    private static String normalizeHeap(String configured) {
        if (configured != null && configured.matches("\\d+[kKmMgG]?")) return configured;
        return DEFAULT_HEAP;
    }

    private static Path resolveJobRoot(String configured) {
        Path root = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir", "."), "easyshell-attachment-parse")
                : Path.of(configured);
        return root.toAbsolutePath().normalize();
    }

    /** Tests assert that a timed-out worker is gone before the permit returns. */
    int activeProcessCount() {
        return activeProcesses.size();
    }

    @PreDestroy
    void shutdown() {
        for (Process process : List.copyOf(activeProcesses)) {
            killAndAwait(process);
        }
    }
}
