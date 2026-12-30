package com.chestlogger.csv;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class CsvTests {
    public static void main(String[] args) throws Exception {
        CsvInitializationTests.main(args);
        LoaderVersionTests.main(args);
        check(CsvCell.number(-340).encoded().equals("-340"), "Negative coordinates remain numbers");
        for (String value : List.of("=1+1", "+cmd", "-text", "@SUM(A1)", "  =1+1", "\tformula")) {
            check(CsvCell.text(value).encoded().startsWith("'"), "Formula prefix is protected: " + value);
        }

        var changes = InventoryDiff.between(Map.of("diamond", 8, "iron", 6),
                Map.of("diamond", 3, "gold", 2));
        check(changes.contains(new InventoryDiff.Change<>("diamond", -5)), "Partial removal count");
        check(changes.contains(new InventoryDiff.Change<>("iron", -6)), "Whole-stack removal count");
        check(changes.contains(new InventoryDiff.Change<>("gold", 2)), "New item addition count");
        check(changes.size() == 3, "Exactly one delta per item");
        check(InventoryDiff.between(Map.of("diamond", 3), Map.of("diamond", 3)).isEmpty(), "No false change");

        Path folder = Files.createTempDirectory("chestlogger-csv-tests-");
        headerEndings(folder.resolve("header.csv"));
        hopperRestarts(folder.resolve("hopper.csv"));
        Path path = folder.resolve("ChestLog/chestlog.csv");
        String unusual = "Diamonds, \"rare\"\r\nUnicode: 日本語 💎";
        try (CsvFile file = new CsvFile(path)) {
            file.append(List.of(row(unusual)));
            // A flush makes the action readable while the server still has the writer open.
            check(parse(path).size() == 2, "Written action is immediately readable");
            try {
                file.append(List.of(row("must not be written"), List.of(CsvCell.text("invalid"))));
                throw new AssertionError("Invalid column count must fail");
            } catch (IllegalArgumentException expected) { }
        }
        check(parse(path).size() == 2, "A malformed second row rejects the whole action");
        try (CsvFile file = new CsvFile(path)) { file.append(List.of(row("second event"))); }
        var parsed = parse(path);
        check(parsed.size() == 3, "Restart appends without repeating the header");
        check(parsed.get(1).get(0).equals(unusual), "Quotes, commas, newlines, and Unicode round-trip");
        check(parsed.get(2).get(0).equals("second event"), "Existing rows preserved");
        check(Files.readString(path).startsWith("\uFEFF"), "Excel encoding marker");
        check(parsed.stream().allMatch(r -> r.size() == CsvFile.COLUMN_COUNT), "Every row matches schema");

        Path paired = folder.resolve("paired.csv");
        var formula = CsvCell.text("  =SUM(1,2)");
        check(formula.encoded().equals("\"'  =SUM(1,2)\""), "Formula protection goes inside CSV quotes");
        var second = row("");
        second.set(1, formula);
        second.set(2, CsvCell.number(-340));
        try (CsvFile file = new CsvFile(paired)) {
            file.append(List.of(row("first"), second));
            String expected = "first" + ",".repeat(CsvFile.COLUMN_COUNT - 1) + "\r\n"
                    + "," + formula.encoded() + ",-340" + ",".repeat(CsvFile.COLUMN_COUNT - 3) + "\r\n";
            check(Files.readString(paired).equals("\uFEFF" + CsvFile.HEADER + "\r\n" + expected),
                    "One append flushes both rows in order, preserving empty cells and CRLF");
        }

        Path invalid = folder.resolve("wrong.csv");
        Files.writeString(invalid, "old,schema\nkeep,this\n");
        expectRejected(invalid);
        check(Files.readString(invalid).equals("old,schema\nkeep,this\n"), "Wrong schema left untouched");
        Files.writeString(invalid, CsvFile.HEADER + "\nunfinished");
        expectRejected(invalid);
        Files.writeString(invalid, CsvFile.HEADER + "\n\"partial\n");
        expectRejected(invalid);

        String emptyColumns = ",".repeat(CsvFile.COLUMN_COUNT - 1);
        String validRecord = "good" + emptyColumns + "\n";
        for (String malformed : List.of(
                "\"partial\r\n",
                emptyColumns + "\"partial\n",
                "short\n",
                ",".repeat(CsvFile.COLUMN_COUNT) + "\n",
                "bare\"quote" + emptyColumns + "\n",
                "\"closed\"text" + emptyColumns + "\n",
                "\"closed\"text" + emptyColumns + "\n" + validRecord,
                "\n" + validRecord,
                validRecord + "\r",
                "good\rbad" + emptyColumns + "\n",
                "\"closed\"" + emptyColumns)) {
            Files.writeString(invalid, CsvFile.HEADER + "\n" + malformed);
            expectRejected(invalid);
        }

        Path valid = folder.resolve("valid.csv");
        Files.writeString(valid, CsvFile.HEADER + "\n");
        try (CsvFile file = new CsvFile(valid)) { file.append(List.of(row("header only"))); }
        // LF record endings and multiline quoted fields are valid, including the last column.
        String multilineRecord = "\"line one\nline two\"" + ",".repeat(CsvFile.COLUMN_COUNT - 2)
                + ",\"last \"\"quote\"\"\r\nline\"\n";
        Files.writeString(valid, CsvFile.HEADER + "\n" + multilineRecord);
        try (CsvFile file = new CsvFile(valid)) { file.append(List.of(row("after multiline"))); }
        var multiline = parse(valid);
        check(multiline.size() == 3, "Valid LF and multiline records accept appends");
        check(multiline.get(1).size() == CsvFile.COLUMN_COUNT, "Multiline record has all columns");
        check(multiline.get(1).get(CsvFile.COLUMN_COUNT - 1).equals("last \"quote\"\r\nline"), "Final quoted field preserved");

        Path legacy = folder.resolve("legacy.csv");
        String legacyRow = "\"old, \"\"quoted\"\"\r\n日本語\"" + ",".repeat(20) + "\r\n";
        String legacyText = "\uFEFF" + CsvFile.LEGACY_HEADER + "\r\n" + legacyRow;
        Files.writeString(legacy, legacyText);
        try (CsvFile file = new CsvFile(legacy)) { file.append(List.of(row("after upgrade"))); }
        var upgraded = parse(legacy);
        check(upgraded.size() == 3 && upgraded.getFirst().equals(List.of(CsvFile.HEADER.split(","))), "Old schema upgrades once");
        check(upgraded.get(1).getFirst().equals("old, \"quoted\"\r\n日本語"), "Upgrade preserves multiline fields");
        check(upgraded.get(1).size() == CsvFile.COLUMN_COUNT && upgraded.get(1).subList(21, 24).stream().allMatch(String::isEmpty),
                "Old rows receive blank new identity columns");
        try (var backups = Files.list(folder)) {
            var backup = backups.filter(p -> p.getFileName().toString().startsWith("legacy.csv.schema21-")).findFirst().orElseThrow();
            check(Files.readString(backup).equals(legacyText), "Upgrade keeps an exact original backup");
        }
        Files.writeString(invalid, CsvFile.LEGACY_HEADER + "\n\"partial\n");
        expectRejected(invalid);
        Files.writeString(invalid, CsvFile.LEGACY_HEADER);
        expectRejected(invalid);

        Path large = folder.resolve("large.csv");
        // Escaped quotes straddle the validator's buffer boundary; the field spans several buffers.
        String largeValue = "a".repeat(64 * 1024 - 2) + "\"\n💎" + "more, \"text\"\r\n".repeat(12000);
        try (CsvFile file = new CsvFile(large)) { file.append(List.of(row(largeValue))); }
        try (CsvFile file = new CsvFile(large)) { file.append(List.of(row("after large field"))); }
        var largeRows = parse(large);
        check(largeRows.size() == 3 && largeRows.get(1).get(0).equals(largeValue), "Large quoted field round-trip");

        Path concurrent = folder.resolve("concurrent.csv");
        try (CsvFile file = new CsvFile(concurrent)) {
            List<Thread> workers = new ArrayList<>();
            List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
            for (int t = 0; t < 4; t++) {
                int id = t;
                Thread thread = new Thread(() -> {
                    try {
                        for (int n = 0; n < 25; n++) file.append(List.of(row(id + ":" + n)));
                    } catch (Throwable e) { failures.add(e); }
                });
                workers.add(thread);
                thread.start();
            }
            for (Thread worker : workers) worker.join();
            check(failures.isEmpty(), "Concurrent writes succeeded");
        }
        check(parse(concurrent).size() == 101, "Concurrent records are intact");
        System.out.println("CSV checks passed: deltas, escaping, Unicode, formulas, flush, restart, headers, hopper pairs, malformed records, large fields, concurrent appends.");
    }

    private static void headerEndings(Path path) throws Exception {
        for (String header : List.of(CsvFile.HEADER, CsvFile.LEGACY_HEADER)) {
            String record = "valid" + ",".repeat(header.split(",").length - 1) + "\n";
            for (String bom : List.of("", "\uFEFF")) {
                Files.writeString(path, bom + header + "\r" + record);
                expectRejected(path);
                Files.writeString(path, bom + header + "\r");
                expectRejected(path);
            }
        }
        // A readLine() implementation would reach the invalid UTF-8 far past the header.
        Files.writeString(path, CsvFile.HEADER + "x".repeat(256 * 1024));
        Files.write(path, new byte[] { (byte) 0xFF }, StandardOpenOption.APPEND);
        check(expectRejected(path).getMessage().contains("CSV header"), "Stop at the first extra header character");
    }

    private static void hopperRestarts(Path path) throws Exception {
        // Keep just the first complete record of a real two-row write, including quoted newlines.
        String event = "transfer, \"one\"\r\n💎";
        var remove = row(event);
        remove.set(12, CsvCell.text("HOPPER_REMOVE"));
        remove.set(13, CsvCell.text("minecraft:diamond"));
        remove.set(14, CsvCell.text("Vault, \"rare\"\r\n日本語"));
        remove.set(15, CsvCell.number(2));
        remove.set(16, CsvCell.number(-2));
        var add = new ArrayList<>(remove);
        add.set(12, CsvCell.text("HOPPER_ADD"));
        add.set(16, CsvCell.number(2));
        try (var file = new CsvFile(path)) { file.append(List.of(remove, add)); }
        String complete = Files.readString(path);
        int cut = complete.lastIndexOf(CsvCell.text(event).encoded());
        try (var file = Files.newByteChannel(path, StandardOpenOption.WRITE)) {
            file.truncate(complete.substring(0, cut).getBytes(StandardCharsets.UTF_8).length);
        }
        check(parse(path).size() == 2, "Crash leaves a header and one structurally valid row");
        check(expectRejected(path).getMessage().contains("CSV record 2 has HOPPER_REMOVE"),
                "Report the orphaned removal by its logical record number");

        for (String header : List.of(CsvFile.HEADER, CsvFile.LEGACY_HEADER)) {
            int columns = header.split(",").length;
            String prefix = header + "\n";
            String start = "event" + ",".repeat(12);
            String end = ",".repeat(columns - 17) + "\n";
            String first = start + "\"HOPPER_REMOVE\",minecraft:stone,,3,\"-3\"" + end;
            String second = "\"event\"" + ",".repeat(12) + "\"HOPPER_ADD\",minecraft:stone,,\"3\",3" + end;
            String other = start + "HOPPER_REMOVE_EXTRA,,\"HOPPER_ADD\",," + end;
            // Matching identifiers on both sides still need to identify a transfer and an item.
            for (String blank : List.of("", " \t ", "\u2003", "\u00a0")) {
                Files.writeString(path, prefix + (first + second).replace("event", blank));
                check(expectRejected(path).getMessage().contains("no hopper event ID"), "Blank hopper event");
                Files.writeString(path, prefix + (first + second).replace("minecraft:stone", blank));
                check(expectRejected(path).getMessage().contains("no hopper item ID"), "Blank hopper item");
            }
            for (String broken : List.of(first, second, first + other, first + first + second,
                    first + second + first, first + second.replace("event", "other"),
                    first + second.replace("event", "ev\"\"ent"),
                    first + second.replace("stone", "sand"), first + second.replace("\"3\",3", "2,2"),
                    first + second.replace("\"3\",3", "3,-3"), first + second.replace("\"3\",3", "2,3"),
                    first + second.replace("\"3\",3", "3,2147483648"),
                    first + second.replace("\"3\",3", "3,invalid"))) {
                Files.writeString(path, prefix + broken);
                expectRejected(path);
            }
            // Several destinations can share an ID. Plugin batches can also include unrelated changes.
            Files.writeString(path, prefix + first + second + first + second + other + ",".repeat(columns - 1) + "\n");
            try (var file = new CsvFile(path)) { file.append(List.of(remove, add)); }
            try (var ignored = new CsvFile(path)) { }
            var records = parse(path);
            check(records.size() == 9 && records.get(5).get(12).equals("HOPPER_REMOVE_EXTRA")
                    && records.get(6).stream().allMatch(String::isEmpty) && records.get(8).getFirst().equals(event),
                    "Complete pairs, unknown actions, and empty cells survive migration and restart");
        }
    }

    private static List<CsvCell> row(String first) {
        List<CsvCell> cells = new ArrayList<>();
        cells.add(CsvCell.text(first));
        while (cells.size() < CsvFile.COLUMN_COUNT) cells.add(CsvCell.text(""));
        return cells;
    }

    private static IOException expectRejected(Path path) throws Exception {
        byte[] original = Files.readAllBytes(path);
        IOException rejection;
        try (CsvFile ignored = new CsvFile(path)) {
            throw new AssertionError("Malformed CSV must be rejected");
        } catch (IOException expected) { rejection = expected; }
        check(java.util.Arrays.equals(original, Files.readAllBytes(path)), "Rejected file left untouched");
        try (var files = Files.list(path.getParent())) {
            check(files.noneMatch(file -> file.getFileName().toString().startsWith(path.getFileName() + ".schema21-")),
                    "Rejected file must not be migrated");
        }
        return rejection;
    }

    public static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Independent reader used to check the produced file, including quoted newlines. */
    public static List<List<String>> parse(Path path) throws IOException {
        String text = Files.readString(path, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else quoted = !quoted;
            } else if (c == ',' && !quoted) {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n' && !quoted) {
                row.add(cell.toString());
                rows.add(List.copyOf(row));
                row.clear();
                cell.setLength(0);
            } else if (c != '\r' || quoted) cell.append(c);
        }
        if (quoted || !row.isEmpty() || !cell.isEmpty()) throw new IOException("Unfinished CSV record");
        return rows;
    }
}
