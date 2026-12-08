package com.f9n.altibase.compare.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class SqlLiteralTest {

    @Test
    void nullAndNumbers() {
        assertEquals("NULL", SqlLiteral.of(null, "VARCHAR"));
        assertEquals("42", SqlLiteral.of(42, "INTEGER"));
        assertEquals("-7", SqlLiteral.of(-7L, "BIGINT"));
        assertEquals("12345.678", SqlLiteral.of(new BigDecimal("12345.678"), "NUMERIC"));
        // no exponent for a BigDecimal, however it was scaled
        assertEquals("100000000000", SqlLiteral.of(new BigDecimal("1E+11"), "NUMBER"));
        assertEquals("1.5E10", SqlLiteral.of(1.5E10, "DOUBLE"));
        assertEquals("1.25", SqlLiteral.of(1.25f, "REAL"));
    }

    @Test
    void notFiniteFloatsAreRefused() {
        assertThrows(SqlLiteral.Unsupported.class, () -> SqlLiteral.of(Double.NaN, "DOUBLE"));
        assertThrows(SqlLiteral.Unsupported.class, () -> SqlLiteral.of(Float.POSITIVE_INFINITY, "REAL"));
    }

    @Test
    void stringsAreQuotedAndStayOnOneLine() {
        assertEquals("'abc'", SqlLiteral.of("abc", "VARCHAR"));
        assertEquals("'it''s'", SqlLiteral.of("it's", "VARCHAR"));
        assertEquals("'a'||CHR(10)||'b'", SqlLiteral.of("a\nb", "VARCHAR"));
        assertEquals("'a'||CHR(13)||''||CHR(10)||'b'", SqlLiteral.of("a\r\nb", "VARCHAR"));
        assertFalse(SqlLiteral.of("x\ny\rz", "VARCHAR").contains("\n"));
        assertFalse(SqlLiteral.of("x\ny\rz", "VARCHAR").contains("\r"));
        // a statement that tries to escape the literal stays inside it
        assertEquals("'x''; DROP TABLE T; --'", SqlLiteral.of("x'; DROP TABLE T; --", "VARCHAR"));
    }

    @Test
    void datesKeepTheMicroseconds() {
        Timestamp ts = Timestamp.valueOf(LocalDateTime.of(2026, 12, 8, 22, 22, 14, 123_456_000));
        assertEquals("TO_DATE('2026-12-08 22:22:14 123456','YYYY-MM-DD HH24:MI:SS SSSSSS')", SqlLiteral.of(ts, "DATE"));
        assertEquals("TO_DATE('2024-01-02 00:00:00 000000','YYYY-MM-DD HH24:MI:SS SSSSSS')",
                SqlLiteral.of(java.sql.Date.valueOf("2024-01-02"), "DATE"));
    }

    @Test
    void bytesNeedAByteType() {
        assertEquals("BYTE'0AFF'", SqlLiteral.of(new byte[] {0x0a, (byte) 0xff}, "BYTE"));
        assertEquals("VARBYTE'0AFF11'", SqlLiteral.of(new byte[] {0x0a, (byte) 0xff, 0x11}, "varbyte"));
        assertThrows(SqlLiteral.Unsupported.class, () -> SqlLiteral.of(new byte[] {1}, "BLOB"));
    }

    @Test
    void unknownTypesAreRefusedWithoutEchoingTheValue() {
        SqlLiteral.Unsupported e = assertThrows(SqlLiteral.Unsupported.class,
                () -> SqlLiteral.of(new java.util.ArrayList<>(), "ARRAY"));
        assertEquals("a ArrayList value (column type ARRAY)", e.getMessage());
    }
}
