package com.f9n.altibase.compare.data;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Turns a value read through JDBC into an Altibase SQL literal, for the fix script. The result
 * is always a single line: a line break inside a string becomes {@code CHR(10)}.
 *
 * <p>A value this class cannot reproduce exactly raises {@link Unsupported}; the script then says
 * so instead of writing something approximate.
 */
final class SqlLiteral {

    /** The value (or its type) cannot be written as a literal. The message never contains the value. */
    static final class Unsupported extends RuntimeException {
        Unsupported(String message) {
            super(message);
        }
    }

    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    private SqlLiteral() {}

    /**
     * @param typeName the column's type name from the catalog, used where the Java type alone does not decide
     */
    static String of(Object value, String typeName) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof String s) {
            return string(s);
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte
                || value instanceof BigInteger) {
            return value.toString();
        }
        if (value instanceof BigDecimal d) {
            return d.toPlainString();
        }
        if (value instanceof Double d) {
            requireFinite(d.isNaN() || d.isInfinite());
            return d.toString();
        }
        if (value instanceof Float f) {
            requireFinite(f.isNaN() || f.isInfinite());
            return f.toString();
        }
        if (value instanceof Timestamp ts) {
            return date(ts.toLocalDateTime());
        }
        if (value instanceof java.sql.Date d) {
            return date(d.toLocalDate().atStartOfDay());
        }
        if (value instanceof byte[] bytes) {
            return bytes(bytes, typeName);
        }
        throw new Unsupported("a " + value.getClass().getSimpleName() + " value (column type " + typeName + ")");
    }

    static String string(String s) {
        String escaped = s.replace("'", "''")
                .replace("\r", "'||CHR(13)||'")
                .replace("\n", "'||CHR(10)||'");
        return "'" + escaped + "'";
    }

    private static void requireFinite(boolean notFinite) {
        if (notFinite) {
            throw new Unsupported("a NaN or infinite floating point value");
        }
    }

    private static String date(LocalDateTime t) {
        return String.format(Locale.ROOT, "TO_DATE('%s %06d','YYYY-MM-DD HH24:MI:SS SSSSSS')",
                SECONDS.format(t), t.getNano() / 1000);
    }

    private static String bytes(byte[] bytes, String typeName) {
        String type = typeName == null ? "" : typeName.toUpperCase(Locale.ROOT);
        if (!type.equals("BYTE") && !type.equals("VARBYTE")) {
            throw new Unsupported("binary data in a " + type + " column");
        }
        StringBuilder sb = new StringBuilder(type).append('\'');
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02X", b));
        }
        return sb.append('\'').toString();
    }
}
