package com.f9n.altibase.compare.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class MergeComparerTest {

    private static Object[] row(Object... v) {
        return v;
    }

    private static List<Object[]> rows(Object[]... r) {
        return new java.util.ArrayList<>(java.util.Arrays.asList(r));
    }

    private static MergeComparer.Result compare(List<Object[]> s, List<Object[]> t, int keys, int max) {
        return MergeComparer.compare(s.iterator(), t.iterator(), keys, max);
    }

    @Test
    void identicalStreamsHaveNoDifferences() {
        var rows = rows(row(1, "a"), row(2, "b"));
        var r = compare(rows, rows, 1, 0);
        assertEquals(0, r.total());
        assertEquals(2, r.sourceRowsRead);
        assertEquals(2, r.targetRowsRead);
    }

    @Test
    void findsRowsOnOneSideOnlyAndChangedRows() {
        var s = rows(row(1, "a"), row(2, "b"), row(4, "d"));
        var t = rows(row(2, "B"), row(3, "c"), row(4, "d"));
        var r = compare(s, t, 1, 0);
        assertEquals(1, r.onlyInSource); // key 1
        assertEquals(1, r.onlyInTarget); // key 3
        assertEquals(1, r.changed); // key 2
        assertEquals(3, r.diffs.size());
        assertEquals(MergeComparer.Kind.ONLY_IN_SOURCE, r.diffs.get(0).kind());
        assertEquals(MergeComparer.Kind.CHANGED, r.diffs.get(1).kind());
        assertEquals(MergeComparer.Kind.ONLY_IN_TARGET, r.diffs.get(2).kind());
    }

    @Test
    void emptySideMeansEverythingIsMissing() {
        var r = compare(rows(row(1), row(2)), rows(), 1, 0);
        assertEquals(2, r.onlyInSource);
        r = compare(rows(), rows(row(1)), 1, 0);
        assertEquals(1, r.onlyInTarget);
    }

    @Test
    void wholeRowKeyMatchesDuplicatesPairwise() {
        // no primary key: the key is the whole row
        var s = rows(row("x", 1), row("x", 1), row("y", 2));
        var t = rows(row("x", 1), row("y", 2));
        var r = compare(s, t, 2, 0);
        assertEquals(1, r.onlyInSource);
        assertEquals(0, r.onlyInTarget);
        assertEquals(0, r.changed);
    }

    @Test
    void stopsAfterTheLimitAndSaysSo() {
        var s = rows(row(1), row(2), row(3), row(4));
        var r = compare(s, rows(), 1, 2);
        assertEquals(2, r.total());
        assertTrue(r.truncated);
        r = compare(s, rows(), 1, 4);
        assertEquals(4, r.total());
        assertFalse(r.truncated); // exactly at the limit is not "more"
    }

    @Test
    void numbersAreComparedByValueNotByType() {
        var s = rows(row(1L, new BigDecimal("2.50")));
        var t = rows(row(1, new BigDecimal("2.5")));
        assertEquals(0, compare(s, t, 1, 0).total());
    }

    @Test
    void nullsSortLastAndEqualNull() {
        var s = rows(row(1, "a"), row(2, null));
        var t = rows(row(1, "a"), row(2, null));
        assertEquals(0, compare(s, t, 1, 0).total());
        var t2 = rows(row(1, "a"), row(2, "z"));
        assertEquals(1, compare(s, t2, 1, 0).changed);
    }

    @Test
    void aListenerSeesEveryDifferenceAndTheScanIgnoresTheLimit() {
        var s = rows(row(1), row(2), row(3), row(4), row(5));
        var seen = new java.util.ArrayList<MergeComparer.RowDiff>();
        var r = MergeComparer.compare(s.iterator(), rows().iterator(), 1, 2, seen::add);
        assertEquals(5, r.total());
        assertEquals(5, seen.size());
        assertEquals(2, r.diffs.size()); // only the first two are kept for the report
        assertTrue(r.listLimited);
        assertFalse(r.truncated);
    }

    @Test
    void listenerWithNoLimitKeepsEverything() {
        var s = rows(row(1), row(2), row(3));
        var r = MergeComparer.compare(s.iterator(), rows().iterator(), 1, 0, d -> {});
        assertEquals(3, r.diffs.size());
        assertFalse(r.listLimited);
    }
}
