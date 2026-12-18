package dev.tinybase.jdbc;

import dev.tinybase.sql.exec.Result;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

/**
 * A statement for SQL text. A query is run to the end when it is executed and its rows are kept in
 * memory, so there is no cursor to close early and {@code setFetchSize} has no effect.
 */
class TinyStatement extends StatementBase {

  final TinyConnection connection;
  private final int resultSetType;
  private final List<String> batch = new ArrayList<>();
  private TinyResultSet current;
  private long updateCount = -1;
  private int maxRows;
  private boolean closed;

  TinyStatement(TinyConnection connection, int resultSetType) {
    this.connection = connection;
    this.resultSetType = resultSetType;
  }

  final void checkOpen() throws SQLException {
    if (closed) {
      throw Errors.closed("the statement");
    }
    connection.checkOpen();
  }

  /** Runs the work, closing the previous result first, and records its outcome. */
  final boolean run(Supplier<Result> work) throws SQLException {
    checkOpen();
    discardResult();
    Result result = connection.call(work);
    return accept(result);
  }

  private boolean accept(Result result) {
    if (result.columns().isEmpty()) {
      updateCount = result.affected();
      return false;
    }
    current = new TinyResultSet(this, limited(result), resultSetType);
    return true;
  }

  private Result limited(Result result) {
    if (maxRows <= 0 || result.rows().size() <= maxRows) {
      return result;
    }
    return new Result(result.columns(), result.types(), result.rows().subList(0, maxRows), maxRows);
  }

  private void discardResult() throws SQLException {
    if (current != null) {
      current.close();
      current = null;
    }
    updateCount = -1;
  }

  private Supplier<Result> sqlWork(String sql) {
    return () -> connection.database().execute(sql);
  }

  @Override
  public boolean execute(String sql) throws SQLException {
    return run(sqlWork(sql));
  }

  @Override
  public ResultSet executeQuery(String sql) throws SQLException {
    if (!execute(sql)) {
      throw new SQLException("the statement does not return rows", Errors.INVALID_STATE);
    }
    return current;
  }

  @Override
  public int executeUpdate(String sql) throws SQLException {
    if (execute(sql)) {
      discardResult();
      throw new SQLException("the statement returns rows; use executeQuery", Errors.INVALID_STATE);
    }
    return (int) updateCount;
  }

  @Override
  public ResultSet getResultSet() throws SQLException {
    checkOpen();
    return current;
  }

  @Override
  public int getUpdateCount() throws SQLException {
    checkOpen();
    return (int) updateCount;
  }

  @Override
  public long getLargeUpdateCount() throws SQLException {
    checkOpen();
    return updateCount;
  }

  @Override
  public boolean getMoreResults() throws SQLException {
    checkOpen();
    discardResult();
    return false;
  }

  @Override
  public void addBatch(String sql) throws SQLException {
    checkOpen();
    batch.add(sql);
  }

  @Override
  public void clearBatch() throws SQLException {
    checkOpen();
    batch.clear();
  }

  /**
   * Runs the statements one after another, each in its own transaction in auto-commit mode. A
   * failure stops the batch and reports the counts of the statements before it.
   */
  @Override
  public int[] executeBatch() throws SQLException {
    checkOpen();
    List<Supplier<Result>> work = batch.stream().map(this::sqlWork).toList();
    batch.clear();
    return runBatch(work);
  }

  final int[] runBatch(List<Supplier<Result>> work) throws SQLException {
    discardResult();
    int[] counts = new int[work.size()];
    for (int i = 0; i < counts.length; i++) {
      try {
        Result result = connection.call(work.get(i));
        if (!result.columns().isEmpty()) {
          throw new SQLException("a batch statement returned rows", Errors.INVALID_STATE);
        }
        counts[i] = (int) result.affected();
      } catch (SQLException e) {
        throw new BatchUpdateException(
            e.getMessage(), e.getSQLState(), e.getErrorCode(), Arrays.copyOf(counts, i), e);
      }
    }
    return counts;
  }

  @Override
  public void setMaxRows(int max) throws SQLException {
    checkOpen();
    if (max < 0) {
      throw new SQLException("the row limit must not be negative", Errors.GENERAL);
    }
    maxRows = max;
  }

  @Override
  public int getMaxRows() throws SQLException {
    checkOpen();
    return maxRows;
  }

  @Override
  public void setFetchSize(int rows) throws SQLException {
    checkOpen();
  }

  @Override
  public int getFetchSize() throws SQLException {
    checkOpen();
    return 0;
  }

  @Override
  public void setFetchDirection(int direction) throws SQLException {
    checkOpen();
  }

  @Override
  public int getFetchDirection() throws SQLException {
    checkOpen();
    return ResultSet.FETCH_FORWARD;
  }

  @Override
  public void setQueryTimeout(int seconds) throws SQLException {
    checkOpen();
  }

  @Override
  public int getQueryTimeout() throws SQLException {
    checkOpen();
    return 0;
  }

  @Override
  public void setEscapeProcessing(boolean enable) throws SQLException {
    checkOpen();
  }

  @Override
  public int getResultSetType() throws SQLException {
    checkOpen();
    return resultSetType;
  }

  @Override
  public int getResultSetConcurrency() throws SQLException {
    checkOpen();
    return ResultSet.CONCUR_READ_ONLY;
  }

  @Override
  public int getResultSetHoldability() throws SQLException {
    checkOpen();
    return ResultSet.HOLD_CURSORS_OVER_COMMIT;
  }

  @Override
  public Connection getConnection() throws SQLException {
    checkOpen();
    return connection;
  }

  @Override
  public SQLWarning getWarnings() throws SQLException {
    checkOpen();
    return null;
  }

  @Override
  public void clearWarnings() throws SQLException {
    checkOpen();
  }

  @Override
  public void close() throws SQLException {
    if (!closed) {
      discardResult();
      closed = true;
    }
  }

  @Override
  public boolean isClosed() {
    return closed;
  }
}
