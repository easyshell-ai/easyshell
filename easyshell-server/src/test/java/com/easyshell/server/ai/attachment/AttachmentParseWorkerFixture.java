package com.easyshell.server.ai.attachment;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Test-only worker mains. They receive the same arguments as the real worker entry
 * point but deterministically time out, fail or emit oversized output instead of
 * parsing a PDF.
 */
public final class AttachmentParseWorkerFixture {
    private AttachmentParseWorkerFixture() {
    }

    public static final class Sleep {
        public static void main(String[] args) throws Exception {
            Thread.sleep(60_000L);
        }
    }

    public static final class Fail {
        public static void main(String[] args) {
            System.exit(7);
        }
    }

    public static final class Oversized {
        public static void main(String[] args) throws Exception {
            Files.write(Path.of("text.txt"), new byte[8192]);
        }
    }

    public static final class HeapProbe {
        public static void main(String[] args) throws Exception {
            Files.writeString(Path.of("text.txt"),
                    Runtime.getRuntime().maxMemory() + "\n" + System.getenv().size());
            Files.writeString(Path.of(AttachmentParseWorker.TEXT_COVERAGE), "1\n1\n0");
        }
    }

    public static final class InvalidCoverage {
        public static void main(String[] args) throws Exception {
            Files.writeString(Path.of("text.txt"), "unproven text");
            Files.writeString(Path.of(AttachmentParseWorker.TEXT_COVERAGE), "2\n1\n0");
        }
    }
}
