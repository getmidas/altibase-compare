package com.f9n.altibase.compare.data;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;

/**
 * Orders and compares column values read through JDBC. NULL is the largest value,
 * which is how Altibase sorts it (ascending, NULLs last). Numbers are compared by
 * value, so 1.0 and 1.00 are equal whatever type the driver hands back.
 */
final class ValueComparator {

    private ValueComparator() {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    static int compare(Object a, Object b) {
        if (a == null || b == null) {
            if (a == b) {
                return 0;
            }
            return a == null ? 1 : -1;
        }
        if (a instanceof byte[] x && b instanceof byte[] y) {
            return Arrays.compareUnsigned(x, y);
        }
        if (a instanceof Number x && b instanceof Number y) {
            return compareNumbers(x, y);
        }
        if (a instanceof java.sql.Timestamp x && b instanceof java.sql.Timestamp y) {
            return x.compareTo(y);
        }
        if (a instanceof java.util.Date x && b instanceof java.util.Date y) {
            return Long.compare(x.getTime(), y.getTime());
        }
        if (a.getClass() == b.getClass() && a instanceof Comparable c) {
            return c.compareTo(b);
        }
        return a.toString().compareTo(b.toString());
    }

    static boolean equal(Object a, Object b) {
        return compare(a, b) == 0;
    }

    private static int compareNumbers(Number a, Number b) {
        if (isFloating(a) || isFloating(b)) {
            return Double.compare(a.doubleValue(), b.doubleValue());
        }
        return toBigDecimal(a).compareTo(toBigDecimal(b));
    }

    private static boolean isFloating(Number n) {
        return n instanceof Double || n instanceof Float;
    }

    private static BigDecimal toBigDecimal(Number n) {
        if (n instanceof BigDecimal d) {
            return d;
        }
        if (n instanceof BigInteger i) {
            return new BigDecimal(i);
        }
        if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
            return BigDecimal.valueOf(n.longValue());
        }
        return new BigDecimal(n.toString());
    }
}
