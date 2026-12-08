package com.f9n.altibase.compare.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Streams the rows of one ordered query. It checks that the rows really come
 * back in the order the merge assumes; a database that sorts a column differently
 * from {@link ValueComparator} would otherwise report rows as missing that are not.
 */
final class ResultSetRows implements Iterator<Object[]>, AutoCloseable {

    private final Statement statement;
    private final ResultSet rs;
    private final int columns;
    private final int keyColumns;
    private final String where;
    private Object[] next;
    private Object[] previous;
    private boolean done;

    ResultSetRows(Connection c, String sql, int columns, int keyColumns, int fetchSize, String where) {
        this.columns = columns;
        this.keyColumns = keyColumns;
        this.where = where;
        try {
            this.statement = c.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            try {
                if (fetchSize > 0) {
                    statement.setFetchSize(fetchSize);
                }
                this.rs = statement.executeQuery(sql);
            } catch (SQLException | RuntimeException e) {
                statement.close();
                throw e;
            }
        } catch (SQLException e) {
            throw new CompareException(where + ": " + e.getMessage(), e);
        }
    }

    @Override
    public boolean hasNext() {
        if (next == null && !done) {
            fetch();
        }
        return next != null;
    }

    @Override
    public Object[] next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        Object[] row = next;
        next = null;
        return row;
    }

    private void fetch() {
        try {
            if (!rs.next()) {
                done = true;
                return;
            }
            Object[] row = new Object[columns];
            for (int i = 0; i < columns; i++) {
                row[i] = rs.getObject(i + 1);
            }
            if (previous != null && MergeComparer.compareKeys(previous, row, keyColumns) > 0) {
                throw new CompareException(where + ": the database returns the rows in an order this tool cannot follow "
                        + "(a key column sorts differently from the Java comparison), so the row compare would be wrong");
            }
            previous = row;
            next = row;
        } catch (SQLException e) {
            throw new CompareException(where + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        try {
            rs.close();
        } catch (SQLException ignored) {
            // closing only
        }
        try {
            statement.close();
        } catch (SQLException ignored) {
            // closing only
        }
    }
}
