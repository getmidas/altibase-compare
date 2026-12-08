package com.f9n.altibase.compare.data;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Everything a run found, plus what it was asked to do. */
public final class Report {

    public final String sourceLabel;
    public final String targetLabel;
    public final DataOptions options;
    public final Instant startedAt;
    public Duration duration = Duration.ZERO;
    public final List<TableResult> tables;
    /** What the fix script holds; null when none was asked for. */
    public FixScript.Summary fix;

    public Report(String sourceLabel, String targetLabel, DataOptions options, Instant startedAt, List<TableResult> tables) {
        this.sourceLabel = sourceLabel;
        this.targetLabel = targetLabel;
        this.options = options;
        this.startedAt = startedAt;
        this.tables = tables;
    }

    /** Tables that differ, by count or by row. This is the "total differences" every format reports. */
    public long totalDifferences() {
        return tables.stream().filter(TableResult::differs).count();
    }

    public long countMismatches() {
        return tables.stream().filter(t -> t.status == TableResult.Status.COUNT_MISMATCH).count();
    }

    public long missingInTarget() {
        return tables.stream().filter(t -> t.status == TableResult.Status.MISSING_IN_TARGET).count();
    }

    public long missingInSource() {
        return tables.stream().filter(t -> t.status == TableResult.Status.MISSING_IN_SOURCE).count();
    }

    public long rowComparedTables() {
        return tables.stream().filter(t -> t.rows != null).count();
    }

    public long rowDifferingTables() {
        return tables.stream().filter(TableResult::rowsDiffer).count();
    }

    /** Whether the replication meta tables could be read on both servers. */
    public boolean replicationKnown() {
        return !tables.isEmpty() && tables.stream().allMatch(TableResult::replicationKnown);
    }

    /** Differing tables that are in a replication on either server: the ones to investigate. */
    public long differingInReplication() {
        return tables.stream().filter(t -> t.differs() && t.replicated()).count();
    }

    /** Differing tables that are in no replication: not a replication problem. */
    public long differingOutsideReplication() {
        return tables.stream().filter(t -> t.differs() && !t.replicated()).count();
    }

    public long failedTables() {
        return tables.stream().filter(TableResult::failed).count();
    }
}
