package com.f9n.altibase.compare.data;

/** Turns a column value into short text for reports. */
final class Render {

    private static final int MAX_LENGTH = 80;

    private Render() {}

    static String value(Object v) {
        if (v == null) {
            return "NULL";
        }
        String s;
        if (v instanceof byte[] bytes) {
            StringBuilder sb = new StringBuilder("0x");
            for (int i = 0; i < Math.min(bytes.length, 16); i++) {
                sb.append(String.format("%02x", bytes[i]));
            }
            if (bytes.length > 16) {
                sb.append("...");
            }
            s = sb.toString();
        } else if (v instanceof java.math.BigDecimal d) {
            s = d.stripTrailingZeros().toPlainString();
        } else {
            s = v.toString();
        }
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() > MAX_LENGTH ? s.substring(0, MAX_LENGTH) + "..." : s;
    }
}
