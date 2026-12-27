package com.chestlogger.csv;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.chestlogger.csv.CsvTests.check;

public final class CsvInitializationTests {
    public static void main(String[] args) throws Exception {
        legacyBufferBoundaries();
        // Linux's full device deterministically fails the initial header flush.
        // The repository's Linux CI also exposes the descriptor table for checking cleanup.
        Path full = Path.of("/dev/full");
        Path descriptors = Path.of("/proc/self/fd");
        if (!Files.exists(full) || !Files.isDirectory(descriptors)) {
            System.out.println("Header-failure descriptor check requires /dev/full and /proc/self/fd; skipped.");
            return;
        }
        Path path = Files.createTempDirectory("chestlogger-header-failure-").resolve("chestlog.csv");
        Files.createSymbolicLink(path, full);
        try {
            long before = openDescriptors(full, descriptors);
            try (var ignored = new CsvFile(path)) {
                throw new AssertionError("Header flush to full device must fail");
            } catch (IOException expected) {
                check(expected.getMessage().contains("No space left on device"), "Original header failure is preserved");
            }
            check(openDescriptors(full, descriptors) == before, "Failed header initialization closes its writer");
        } finally {
            Files.delete(path);
            Files.delete(path.getParent());
        }
        System.out.println("CSV header initialization failure check passed.");
    }

    private static void legacyBufferBoundaries() throws IOException {
        Path folder = Files.createTempDirectory("chestlogger-legacy-");
        Path path = folder.resolve("chestlog.csv");
        try {
            // Split an escaped quote across the first read and a quoted CRLF across the second.
            int size = 64 * 1024;
            String blanks = ",".repeat(20);
            String first = "\"" + "a".repeat(size - 2) + "\"\"" + "b".repeat(size - 2)
                    + "\r\n日本語 💎\nlast\"" + blanks;
            String second = "after" + blanks;
            String original = CsvFile.LEGACY_HEADER + "\n" + first + "\n" + second + "\r\n";
            String malformed = original + "x".repeat(size) + "\"bad" + blanks + "\n";
            Files.writeString(path, malformed);
            try (var ignored = new CsvFile(path)) {
                throw new AssertionError("Quote after long unquoted text must fail");
            } catch (IOException expected) {
                check(expected.getMessage().contains("CSV record 4 has quote inside an unquoted field"),
                        "Report the logical record after multiline data");
            }
            check(Files.readString(path).equals(malformed), "Malformed legacy file remains untouched");

            Files.writeString(path, original);
            try (var ignored = new CsvFile(path)) { }
            String expected = "\uFEFF" + CsvFile.HEADER + "\r\n" + first + ",,,\r\n" + second + ",,,\r\n";
            check(Files.readString(path).equals(expected), "Upgrade changes only the header and record endings");
            try (var files = Files.list(folder)) {
                var backups = files.filter(file -> !file.equals(path)).toList();
                check(backups.size() == 1 && Files.readString(backups.getFirst()).equals(original),
                        "Only a successful migration creates a backup with the original bytes");
            }
        } finally {
            try (var files = Files.list(folder)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(folder);
        }
    }

    private static long openDescriptors(Path target, Path descriptors) throws IOException {
        try (var entries = Files.list(descriptors)) {
            return entries.filter(entry -> {
                try { return Files.readSymbolicLink(entry).equals(target); }
                catch (IOException vanished) { return false; }
            }).count();
        }
    }
}
