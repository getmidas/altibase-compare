package com.f9n.altibase.compare.data;

import java.util.ArrayList;
import java.util.List;

/** The outcome for one table. */
public final class TableResult {

    public enum Status {
        MATCH,
        COUNT_MISMATCH,
        MISSING_IN_SOURCE,
        MISSING_IN_TARGET,
        ERROR
    }

    /** One column that differs in a changed row; the values are null unless --show-values. */
    public record ColumnChange(String column, String source, String target) {}

    /** One differing row, described without its values unless --show-values. */
    public record RowDiffView(String kind, String key, List<ColumnChange> changes) {}

    /** The row-based part. */
    public static final class Rows {
        public List<String> keyColumns = List.of();
        public boolean keyIsPrimaryKey;
        public List<String> comparedColumns = List.of();
        /** Columns left out (LOBs, spatial). */
        public List<String> skippedColumns = List.of();
        public List<String> sourceOnlyColumns = List.of();
        public List<String> targetOnlyColumns = List.of();
        public long onlyInSource;
        public long onlyInTarget;
        public long changed;
        public long sourceRowsRead;
        public long targetRowsRead;
        public boolean truncated;
        /** The whole table was compared, but only the first differences are listed. */
        public boolean listLimited;
        public List<RowDiffView> diffs = new ArrayList<>();
        public long millis;
        public String error;

        public long total() {
            return onlyInSource + onlyInTarget + changed;
        }
    }

    public final TableRef table;
    public Long sourceCount;
    public Long targetCount;
    public Status status = Status.MATCH;
    public String error;
    /** null when no row compare ran; see {@link #rowCompareSkipped}. */
    public Rows rows;
    public String rowCompareSkipped;
    /** The replications the table is in on each server; null when the meta tables could not be read. */
    public List<Replications.Item> sourceReplication;
    public List<Replications.Item> targetReplication;

    public TableResult(TableRef table) {
        this.table = table;
    }

    /** Whether the replication information is known for both servers. */
    public boolean replicationKnown() {
        return sourceReplication != null && targetReplication != null;
    }

    /** In a replication on either server. */
    public boolean replicated() {
        return (sourceReplication != null && !sourceReplication.isEmpty())
                || (targetReplication != null && !targetReplication.isEmpty());
    }

    public boolean countsDiffer() {
        return status == Status.COUNT_MISMATCH || status == Status.MISSING_IN_SOURCE || status == Status.MISSING_IN_TARGET;
    }

    public boolean rowsDiffer() {
        return rows != null && rows.error == null && rows.total() > 0;
    }

    public boolean differs() {
        return countsDiffer() || rowsDiffer();
    }

    public boolean failed() {
        return error != null || (rows != null && rows.error != null);
    }
}
