package com.chestlogger.csv;

/** Text is protected against spreadsheet formulas; numeric cells stay numeric. */
public record CsvCell(String value, boolean numeric) {
    public static CsvCell text(String value) {
        return new CsvCell(value == null ? "" : value, false);
    }

    public static CsvCell number(int value) {
        return new CsvCell(Integer.toString(value), true);
    }

    public String encoded() {
        var result = new StringBuilder(value.length() + 2);
        appendEncodedTo(result);
        return result.toString();
    }

    void appendEncodedTo(StringBuilder out) {
        if (value.isEmpty()) return;
        int quote = value.indexOf('"');
        boolean quoted = quote >= 0 || value.indexOf(',') >= 0
                || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
        if (quoted) out.append('"');
        if (!numeric) {
            // Spaces can hide a formula prefix in spreadsheet importers.
            String trimmed = value.stripLeading();
            if ((!trimmed.isEmpty() && "=+-@".indexOf(trimmed.charAt(0)) >= 0)
                    || "\t\r\n".indexOf(value.charAt(0)) >= 0) {
                out.append('\'');
            }
        }
        int start = 0;
        while (quote >= 0) {
            out.append(value, start, quote).append("\"\"");
            start = quote + 1;
            quote = value.indexOf('"', start);
        }
        out.append(value, start, value.length());
        if (quoted) out.append('"');
    }
}
