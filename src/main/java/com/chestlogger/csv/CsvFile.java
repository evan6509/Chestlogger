package com.chestlogger.csv;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/** One append-only UTF-8 file, flushed after every player action or hopper transfer. */
public final class CsvFile implements Closeable {
    public static final String LEGACY_HEADER = "event_id,timestamp,date,time,timezone,dimension,container,x,y,z,player,player_uuid,action,item_id,item_name,quantity,quantity_delta,item_data,related_x,related_y,related_z";
    public static final String HEADER = LEGACY_HEADER + ",entity_uuid,related_entity_uuid,storage_owner_uuid";
    public static final int COLUMN_COUNT = HEADER.split(",").length;
    private final BufferedWriter writer;

    public CsvFile(Path path) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        boolean fresh = !Files.exists(path) || Files.size(path) == 0;
        if (!fresh) {
            boolean legacy;
            try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                legacy = LEGACY_HEADER.equals(readHeader(reader, path));
                validateRecords(reader, path, legacy ? 21 : COLUMN_COUNT);
            }
            if (legacy) upgrade(path);
        }
        writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        if (fresh) {
            // Excel recognizes the encoding when opening the CSV directly.
            try {
                writer.write("\uFEFF" + HEADER + "\r\n");
                writer.flush();
            } catch (IOException failure) {
                try { writer.close(); }
                catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                throw failure;
            }
        }
    }

    private static final int READ_BUFFER_SIZE = 64 * 1024;

    /** The legacy header is an exact prefix. Consume at most one header and its LF or CRLF. */
    private static String readHeader(BufferedReader reader, Path path) throws IOException {
        int c = reader.read();
        if (c == '\uFEFF') c = reader.read();
        int length = 0;
        while (length < HEADER.length() && c == HEADER.charAt(length)) {
            length++;
            c = reader.read();
        }
        if (c == '\r') c = reader.read();
        if (c != '\n' || (length != HEADER.length() && length != LEGACY_HEADER.length())) {
            throw new IOException("CSV header does not match or lacks LF/CRLF; refusing to append: " + path);
        }
        return length == LEGACY_HEADER.length() ? LEGACY_HEADER : HEADER;
    }

    private enum FieldState { START, UNQUOTED, QUOTED, CLOSED }

    /** Both writers emit one adjacent remove/add pair per destination, even when pairs share an ID. */
    private static final class HopperPairs {
        // Keep one extra character to distinguish oversized metadata from valid prefixes.
        private static final int FIELD_LIMIT = 64 * 1024;
        private record Removal(String event, String item, int count) { }
        private Removal pending;
        private final StringBuilder event = new StringBuilder();
        private final StringBuilder action = new StringBuilder();
        private final StringBuilder item = new StringBuilder();
        private final StringBuilder quantity = new StringBuilder();
        private final StringBuilder delta = new StringBuilder();
        private StringBuilder field;

        // One-based columns shared by both schemas. Never buffer names, item data, or entire rows.
        void startField(int column) {
            field = switch (column) {
                case 1 -> event;
                case 13 -> action;
                case 14 -> item;
                case 16 -> quantity;
                case 17 -> delta;
                default -> null;
            };
            if (field != null) field.setLength(0);
        }

        void accept(char c) {
            if (field != null && field.length() <= FIELD_LIMIT) field.append(c);
        }

        void accept(char[] buffer, int start, int length) {
            if (field != null && field.length() <= FIELD_LIMIT) {
                field.append(buffer, start, Math.min(length, FIELD_LIMIT + 1 - field.length()));
            }
        }

        void endRecord(Path path, long record) throws IOException {
            boolean add = "HOPPER_ADD".contentEquals(action);
            if (!add) {
                requireComplete(path, record - 1);
                if (!"HOPPER_REMOVE".contentEquals(action)) return;
            } else if (pending == null) {
                throw malformed(path, record, "HOPPER_ADD without a preceding HOPPER_REMOVE");
            }
            if (event.length() > FIELD_LIMIT || item.length() > FIELD_LIMIT
                    || quantity.length() > FIELD_LIMIT || delta.length() > FIELD_LIMIT) {
                throw malformed(path, record, "oversized hopper ID or quantity");
            }
            if (blank(event)) throw malformed(path, record, "no hopper event ID");
            if (blank(item)) throw malformed(path, record, "no hopper item ID");
            int count = number(quantity, path, record);
            if (count <= 0 || number(delta, path, record) != (add ? count : -count)) {
                throw malformed(path, record, "inconsistent hopper quantity and delta");
            }
            if (!add) {
                pending = new Removal(event.toString(), item.toString(), count);
            } else {
                if (!pending.event.contentEquals(event) || !pending.item.contentEquals(item) || pending.count != count) {
                    throw malformed(path, record, "HOPPER_ADD inconsistent with the preceding HOPPER_REMOVE");
                }
                pending = null;
            }
        }

        private static boolean blank(StringBuilder value) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (!Character.isWhitespace(c) && !Character.isSpaceChar(c)) return false;
            }
            return true;
        }

        private static int number(StringBuilder value, Path path, long record) throws IOException {
            try {
                return Integer.parseInt(value, 0, value.length(), 10);
            } catch (NumberFormatException invalid) {
                throw malformed(path, record, "invalid hopper quantity or delta");
            }
        }

        void requireComplete(Path path, long record) throws IOException {
            if (pending != null) throw malformed(path, record, "HOPPER_REMOVE without a following HOPPER_ADD");
        }
    }

    /** Validate once on startup, keeping memory bounded even for a large log. */
    private static void validateRecords(BufferedReader reader, Path path, int expectedColumns) throws IOException {
        FieldState state = FieldState.START;
        int columns = 1;
        var pairs = new HopperPairs();
        pairs.startField(columns);
        long record = 2;
        boolean recordStarted = false;
        boolean expectLineFeed = false;
        char[] buffer = new char[READ_BUFFER_SIZE];
        int length;
        while ((length = reader.read(buffer)) != -1) {
            for (int i = 0; i < length; i++) {
                char c = buffer[i];
                if (state == FieldState.QUOTED) {
                    if (c == '"') state = FieldState.CLOSED;
                    else pairs.accept(c);
                    continue;
                }
                if (expectLineFeed) {
                    if (c != '\n') throw malformed(path, record, "carriage return without a line feed");
                    expectLineFeed = false;
                } else if (c == '\r') {
                    expectLineFeed = true;
                    continue;
                }
                if (c == '\n') {
                    if (columns != expectedColumns) {
                        throw malformed(path, record, "expected " + expectedColumns + " columns, found " + columns);
                    }
                    pairs.endRecord(path, record);
                    state = FieldState.START;
                    columns = 1;
                    pairs.startField(columns);
                    recordStarted = false;
                    record++;
                    continue;
                }
                recordStarted = true;
                if (c == ',') {
                    columns++;
                    if (columns > expectedColumns) throw malformed(path, record, "too many columns");
                    pairs.startField(columns);
                    state = FieldState.START;
                } else if (c == '"') {
                    if (state == FieldState.UNQUOTED) throw malformed(path, record, "quote inside an unquoted field");
                    // A quote after a closing quote is an escaped quote within the same field.
                    if (state == FieldState.CLOSED) pairs.accept(c);
                    state = FieldState.QUOTED;
                } else {
                    if (state == FieldState.CLOSED) throw malformed(path, record, "text after a closing quote");
                    state = FieldState.UNQUOTED;
                    // A quote, comma, CR or LF can never be greater than comma.
                    int start = i;
                    while (i + 1 < length && buffer[i + 1] > ',') i++;
                    pairs.accept(buffer, start, i - start + 1);
                }
            }
        }
        if (state == FieldState.QUOTED) throw malformed(path, record, "unfinished quoted field");
        if (recordStarted || expectLineFeed) throw malformed(path, record, "unfinished final row");
        pairs.requireComplete(path, record - 1);
    }

    /** Preserve every existing field and a byte-for-byte backup before replacing a validated old schema. */
    private static void upgrade(Path path) throws IOException {
        Path temporary = Files.createTempFile(path.toAbsolutePath().getParent(), "chestlog-upgrade-", ".csv");
        try {
            try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8);
                 var output = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                if (!LEGACY_HEADER.equals(readHeader(reader, path))) {
                    throw new IOException("CSV header changed during upgrade: " + path);
                }
                output.write("\uFEFF" + HEADER + "\r\n");
                char[] buffer = new char[READ_BUFFER_SIZE];
                char[] suffix = ",,,\r\n".toCharArray();
                // Carry quote state across reads. Escaped quotes toggle it twice.
                boolean quoted = false;
                int length;
                while ((length = reader.read(buffer)) != -1) {
                    int start = 0;
                    for (int i = 0; i < length; i++) {
                        char c = buffer[i];
                        if (c == '"') quoted = !quoted;
                        if (quoted || (c != '\r' && c != '\n')) continue;
                        // Copy each span unchanged. Outside quotes, discard CR and expand LF.
                        if (i > start) output.write(buffer, start, i - start);
                        if (c == '\n') output.write(suffix);
                        start = i + 1;
                    }
                    if (start < length) output.write(buffer, start, length - start);
                }
            }
            Path backup = path.resolveSibling(path.getFileName() + ".schema21-" + java.util.UUID.randomUUID() + ".bak");
            Files.copy(path, backup);
            Files.move(temporary, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static IOException malformed(Path path, long record, String reason) {
        return new IOException("CSV record " + record + " has " + reason
                + "; repair it before restarting: " + path);
    }

    public synchronized void append(List<List<CsvCell>> rows) throws IOException {
        for (List<CsvCell> row : rows) {
            if (row.size() != COLUMN_COUNT) throw new IllegalArgumentException("Incorrect CSV column count");
        }
        // Reuse the buffer within this action without retaining large item data across actions.
        var line = new StringBuilder(384);
        for (List<CsvCell> row : rows) {
            line.setLength(0);
            for (int i = 0; i < COLUMN_COUNT; i++) {
                if (i > 0) line.append(',');
                row.get(i).appendEncodedTo(line);
            }
            writer.write(line.toString());
            writer.write("\r\n");
        }
        writer.flush();
    }

    @Override
    public synchronized void close() throws IOException {
        writer.close();
    }
}
