package com.f9n.altibase.compare.data;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Compares two row streams that are both sorted by their first {@code keyColumns}
 * columns, in one pass and with constant memory (merge join). A row whose key is
 * on one side only is a difference; so is a row whose key is on both sides but
 * whose other columns are not equal.
 */
public final class MergeComparer {

    public enum Kind {
        ONLY_IN_SOURCE,
        ONLY_IN_TARGET,
        CHANGED
    }

    public record RowDiff(Kind kind, Object[] source, Object[] target) {}

    public static final class Result {
        public long onlyInSource;
        public long onlyInTarget;
        public long changed;
        public long sourceRowsRead;
        public long targetRowsRead;
        /** The scan stopped at the difference limit; there may be more. */
        public boolean truncated;
        /** The scan went on (a listener saw every difference) but {@link #diffs} holds only the first ones. */
        public boolean listLimited;
        public final List<RowDiff> diffs = new ArrayList<>();

        public long total() {
            return onlyInSource + onlyInTarget + changed;
        }
    }

    private MergeComparer() {}

    /**
     * @param maxDiffs stop at the first difference beyond this many (0 = no limit)
     */
    public static Result compare(Iterator<Object[]> source, Iterator<Object[]> target, int keyColumns, int maxDiffs) {
        return compare(source, target, keyColumns, maxDiffs, null);
    }

    /**
     * @param maxDiffs without a listener: stop at the first difference beyond this many (0 = no limit).
     *     With a listener the scan always runs to the end, because the listener needs every
     *     difference; the limit then only caps how many are kept in {@link Result#diffs}.
     * @param listener called for every difference, in key order, or null
     */
    public static Result compare(Iterator<Object[]> source, Iterator<Object[]> target, int keyColumns, int maxDiffs,
            Consumer<RowDiff> listener) {
        Result r = new Result();
        Object[] a = advance(source, r, true);
        Object[] b = advance(target, r, false);
        while (a != null || b != null) {
            int c;
            if (a == null) {
                c = 1;
            } else if (b == null) {
                c = -1;
            } else {
                c = compareKeys(a, b, keyColumns);
            }
            if (c < 0) {
                if (!record(r, maxDiffs, listener, new RowDiff(Kind.ONLY_IN_SOURCE, a, null))) {
                    return r;
                }
                a = advance(source, r, true);
            } else if (c > 0) {
                if (!record(r, maxDiffs, listener, new RowDiff(Kind.ONLY_IN_TARGET, null, b))) {
                    return r;
                }
                b = advance(target, r, false);
            } else {
                if (!rowsEqual(a, b)) {
                    if (!record(r, maxDiffs, listener, new RowDiff(Kind.CHANGED, a, b))) {
                        return r;
                    }
                }
                a = advance(source, r, true);
                b = advance(target, r, false);
            }
        }
        return r;
    }

    static int compareKeys(Object[] a, Object[] b, int keyColumns) {
        for (int i = 0; i < keyColumns; i++) {
            int c = ValueComparator.compare(a[i], b[i]);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    static boolean rowsEqual(Object[] a, Object[] b) {
        for (int i = 0; i < a.length; i++) {
            if (!ValueComparator.equal(a[i], b[i])) {
                return false;
            }
        }
        return true;
    }

    private static Object[] advance(Iterator<Object[]> it, Result r, boolean source) {
        if (!it.hasNext()) {
            return null;
        }
        if (source) {
            r.sourceRowsRead++;
        } else {
            r.targetRowsRead++;
        }
        return it.next();
    }

    /** @return false when the limit is exceeded and the scan must stop */
    private static boolean record(Result r, int maxDiffs, Consumer<RowDiff> listener, RowDiff d) {
        if (listener == null && maxDiffs > 0 && r.total() >= maxDiffs) {
            r.truncated = true;
            return false;
        }
        switch (d.kind()) {
            case ONLY_IN_SOURCE -> r.onlyInSource++;
            case ONLY_IN_TARGET -> r.onlyInTarget++;
            case CHANGED -> r.changed++;
        }
        if (listener != null) {
            listener.accept(d);
        }
        if (maxDiffs == 0 || r.diffs.size() < maxDiffs) {
            r.diffs.add(d);
        } else {
            r.listLimited = true;
        }
        return true;
    }
}
