package dev.tinybase.jdbc;

import dev.tinybase.sql.exec.Result;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * A statement parsed once and run with parameters. Parameters are numbered from 1 and must be set
 * without gaps; they stay set between runs until {@link #clearParameters()}.
 */
final class TinyPreparedStatement extends PreparedStatementBase {

  private final String sql;
  private final dev.tinybase.api.PreparedStatement prepared;
  private final TreeMap<Integer, Object> parameters = new TreeMap<>();
  private final List<Object[]> batch = new ArrayList<>();

  TinyPreparedStatement(TinyConnection connection, int resultSetType, String sql)
      throws SQLException {
    super(connection, resultSetType);
    this.sql = sql;
    connection.checkOpen();
    try {
      this.prepared = connection.database().prepare(sql);
    } catch (RuntimeException e) {
      throw Errors.of(e);
    }
  }

  /** The values in parameter order; fails when a number below the highest is not set. */
  private Object[] snapshot() throws SQLException {
    int count = parameters.isEmpty() ? 0 : parameters.lastKey();
    Object[] values = new Object[count];
    for (int i = 1; i <= count; i++) {
      if (!parameters.containsKey(i)) {
        throw new SQLException("parameter " + i + " is not set", Errors.INVALID_STATE);
      }
      values[i - 1] = parameters.get(i);
    }
    return values;
  }

  private Supplier<Result> work(Object[] values) {
    return () -> prepared.execute(values);
  }

  @Override
  public boolean execute() throws SQLException {
    checkOpen();
    return run(work(snapshot()));
  }

  @Override
  public ResultSet executeQuery() throws SQLException {
    if (!execute()) {
      throw new SQLException("the statement does not return rows", Errors.INVALID_STATE);
    }
    return getResultSet();
  }

  @Override
  public int executeUpdate() throws SQLException {
    if (execute()) {
      getMoreResults();
      throw new SQLException("the statement returns rows; use executeQuery", Errors.INVALID_STATE);
    }
    return getUpdateCount();
  }

  @Override
  public void addBatch() throws SQLException {
    checkOpen();
    batch.add(snapshot());
  }

  @Override
  public void clearBatch() throws SQLException {
    checkOpen();
    batch.clear();
  }

  @Override
  public int[] executeBatch() throws SQLException {
    checkOpen();
    List<Supplier<Result>> work = batch.stream().map(this::work).toList();
    batch.clear();
    return runBatch(work);
  }

  @Override
  public void clearParameters() throws SQLException {
    checkOpen();
    parameters.clear();
  }

  @Override
  public ResultSetMetaData getMetaData() throws SQLException {
    checkOpen();
    return null;
  }

  // The methods that take SQL text belong to Statement; JDBC wants them to fail here.

  @Override
  public boolean execute(String text) throws SQLException {
    throw textNotAllowed();
  }

  @Override
  public ResultSet executeQuery(String text) throws SQLException {
    throw textNotAllowed();
  }

  @Override
  public int executeUpdate(String text) throws SQLException {
    throw textNotAllowed();
  }

  @Override
  public void addBatch(String text) throws SQLException {
    throw textNotAllowed();
  }

  private SQLException textNotAllowed() {
    return new SQLException("a prepared statement takes no SQL text: " + sql, Errors.INVALID_STATE);
  }

  // ---- parameters ----

  private void set(int index, Object value) throws SQLException {
    checkOpen();
    if (index < 1) {
      throw new SQLException("parameter numbers start at 1, not " + index, Errors.GENERAL);
    }
    parameters.put(index, value);
  }

  @Override
  public void setNull(int index, int sqlType) throws SQLException {
    set(index, null);
  }

  @Override
  public void setNull(int index, int sqlType, String typeName) throws SQLException {
    set(index, null);
  }

  @Override
  public void setBoolean(int index, boolean value) throws SQLException {
    set(index, value);
  }

  @Override
  public void setByte(int index, byte value) throws SQLException {
    set(index, (long) value);
  }

  @Override
  public void setShort(int index, short value) throws SQLException {
    set(index, (long) value);
  }

  @Override
  public void setInt(int index, int value) throws SQLException {
    set(index, (long) value);
  }

  @Override
  public void setLong(int index, long value) throws SQLException {
    set(index, value);
  }

  @Override
  public void setFloat(int index, float value) throws SQLException {
    set(index, (double) value);
  }

  @Override
  public void setDouble(int index, double value) throws SQLException {
    set(index, value);
  }

  @Override
  public void setBigDecimal(int index, BigDecimal value) throws SQLException {
    set(index, value == null ? null : value.doubleValue());
  }

  @Override
  public void setString(int index, String value) throws SQLException {
    set(index, value);
  }

  @Override
  public void setObject(int index, Object value) throws SQLException {
    set(index, toParameter(value));
  }

  @Override
  public void setObject(int index, Object value, int targetSqlType) throws SQLException {
    setObject(index, value);
  }

  @Override
  public void setObject(int index, Object value, int targetSqlType, int scaleOrLength)
      throws SQLException {
    setObject(index, value);
  }

  private static Object toParameter(Object value) throws SQLException {
    return switch (value) {
      case null -> null;
      case Long l -> l;
      case Integer i -> i.longValue();
      case Short s -> s.longValue();
      case Byte b -> b.longValue();
      case Double d -> d;
      case Float f -> f.doubleValue();
      case BigDecimal d -> d.doubleValue();
      case Boolean b -> b;
      case String s -> s;
      case Character c -> c.toString();
      default ->
          throw new SQLException(
              "cannot use a " + value.getClass().getName() + " as a parameter", Errors.BAD_VALUE);
    };
  }
}
