package dev.tinybase.jdbc;

import dev.tinybase.sql.exec.Result;
import java.math.BigDecimal;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/**
 * The rows of a finished query, held in memory. {@link #getRow()} counts from 1, with 0 before the
 * first row and {@code size + 1} after the last. Only a scrollable result set may move backwards.
 */
final class TinyResultSet extends ResultSetBase {

  private final Statement statement;
  private final Result result;
  private final List<Object[]> rows;
  private final int type;
  private int position;
  private boolean wasNull;
  private boolean closed;

  TinyResultSet(Statement statement, Result result, int type) {
    this.statement = statement;
    this.result = result;
    this.rows = result.rows();
    this.type = type;
  }

  /** A result of the driver itself, for example the answer of DatabaseMetaData. */
  static TinyResultSet of(Result result) {
    return new TinyResultSet(null, result, TYPE_SCROLL_INSENSITIVE);
  }

  private void checkOpen() throws SQLException {
    if (closed) {
      throw Errors.closed("the result set");
    }
  }

  private void checkScrollable() throws SQLException {
    checkOpen();
    if (type == TYPE_FORWARD_ONLY) {
      throw new SQLException("the result set is forward only", Errors.INVALID_STATE);
    }
  }

  // ---- movement ----

  @Override
  public boolean next() throws SQLException {
    checkOpen();
    if (position <= rows.size()) {
      position++;
    }
    return position <= rows.size();
  }

  @Override
  public boolean previous() throws SQLException {
    checkScrollable();
    if (position > 0) {
      position--;
    }
    return position >= 1;
  }

  @Override
  public void beforeFirst() throws SQLException {
    checkScrollable();
    position = 0;
  }

  @Override
  public void afterLast() throws SQLException {
    checkScrollable();
    position = rows.size() + 1;
  }

  @Override
  public boolean first() throws SQLException {
    return absolute(1);
  }

  @Override
  public boolean last() throws SQLException {
    return absolute(-1);
  }

  @Override
  public boolean absolute(int row) throws SQLException {
    checkScrollable();
    if (row >= 0) {
      position = Math.min(row, rows.size() + 1);
    } else {
      position = Math.max(rows.size() + 1 + row, 0);
    }
    return isOnRow();
  }

  @Override
  public boolean relative(int offset) throws SQLException {
    checkScrollable();
    position = (int) Math.max(0, Math.min((long) position + offset, rows.size() + 1L));
    return isOnRow();
  }

  private boolean isOnRow() {
    return position >= 1 && position <= rows.size();
  }

  @Override
  public boolean isBeforeFirst() throws SQLException {
    checkOpen();
    return position == 0 && !rows.isEmpty();
  }

  @Override
  public boolean isAfterLast() throws SQLException {
    checkOpen();
    return position > rows.size() && !rows.isEmpty();
  }

  @Override
  public boolean isFirst() throws SQLException {
    checkOpen();
    return position == 1 && !rows.isEmpty();
  }

  @Override
  public boolean isLast() throws SQLException {
    checkOpen();
    return position == rows.size() && !rows.isEmpty();
  }

  @Override
  public int getRow() throws SQLException {
    checkOpen();
    return isOnRow() ? position : 0;
  }

  // ---- state ----

  @Override
  public void close() {
    closed = true;
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public boolean wasNull() throws SQLException {
    checkOpen();
    return wasNull;
  }

  @Override
  public Statement getStatement() throws SQLException {
    checkOpen();
    return statement;
  }

  @Override
  public ResultSetMetaData getMetaData() throws SQLException {
    checkOpen();
    return new TinyResultSetMetaData(result);
  }

  @Override
  public int findColumn(String label) throws SQLException {
    checkOpen();
    List<String> columns = result.columns();
    for (int i = 0; i < columns.size(); i++) {
      if (columns.get(i).equalsIgnoreCase(label)) {
        return i + 1;
      }
    }
    throw new SQLException("no column called " + label, Errors.GENERAL);
  }

  @Override
  public int getType() throws SQLException {
    checkOpen();
    return type;
  }

  @Override
  public int getConcurrency() throws SQLException {
    checkOpen();
    return CONCUR_READ_ONLY;
  }

  @Override
  public int getHoldability() throws SQLException {
    checkOpen();
    return HOLD_CURSORS_OVER_COMMIT;
  }

  @Override
  public int getFetchDirection() throws SQLException {
    checkOpen();
    return FETCH_FORWARD;
  }

  @Override
  public void setFetchDirection(int direction) throws SQLException {
    checkOpen();
  }

  @Override
  public int getFetchSize() throws SQLException {
    checkOpen();
    return 0;
  }

  @Override
  public void setFetchSize(int rows) throws SQLException {
    checkOpen();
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

  // ---- values ----

  private Object value(int column) throws SQLException {
    checkOpen();
    if (!isOnRow()) {
      throw new SQLException("the result set is not on a row", Errors.INVALID_STATE);
    }
    if (column < 1 || column > result.columns().size()) {
      throw new SQLException("column " + column + " does not exist", Errors.OUT_OF_RANGE);
    }
    Object value = rows.get(position - 1)[column - 1];
    wasNull = value == null;
    return value;
  }

  @Override
  public Object getObject(int column) throws SQLException {
    return value(column);
  }

  @Override
  public Object getObject(String label) throws SQLException {
    return value(findColumn(label));
  }

  @Override
  public <T> T getObject(int column, Class<T> type) throws SQLException {
    Object value = value(column);
    if (value == null) {
      return null;
    }
    Object converted =
        switch (type.getName()) {
          case "java.lang.Object" -> value;
          case "java.lang.String" -> text(value);
          case "java.lang.Long" -> integer(value, Long.MIN_VALUE, Long.MAX_VALUE);
          case "java.lang.Integer" -> (int) integer(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
          case "java.lang.Short" -> (short) integer(value, Short.MIN_VALUE, Short.MAX_VALUE);
          case "java.lang.Byte" -> (byte) integer(value, Byte.MIN_VALUE, Byte.MAX_VALUE);
          case "java.lang.Double" -> decimal(value);
          case "java.lang.Float" -> (float) decimal(value);
          case "java.lang.Boolean" -> bool(value);
          case "java.math.BigDecimal" -> bigDecimal(value);
          default ->
              throw new SQLException("cannot convert to " + type.getName(), Errors.BAD_VALUE);
        };
    return type.cast(converted);
  }

  @Override
  public <T> T getObject(String label, Class<T> type) throws SQLException {
    return getObject(findColumn(label), type);
  }

  @Override
  public String getString(int column) throws SQLException {
    Object value = value(column);
    return value == null ? null : text(value);
  }

  @Override
  public String getString(String label) throws SQLException {
    return getString(findColumn(label));
  }

  @Override
  public long getLong(int column) throws SQLException {
    Object value = value(column);
    return value == null ? 0 : integer(value, Long.MIN_VALUE, Long.MAX_VALUE);
  }

  @Override
  public long getLong(String label) throws SQLException {
    return getLong(findColumn(label));
  }

  @Override
  public int getInt(int column) throws SQLException {
    Object value = value(column);
    return value == null ? 0 : (int) integer(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
  }

  @Override
  public int getInt(String label) throws SQLException {
    return getInt(findColumn(label));
  }

  @Override
  public short getShort(int column) throws SQLException {
    Object value = value(column);
    return value == null ? 0 : (short) integer(value, Short.MIN_VALUE, Short.MAX_VALUE);
  }

  @Override
  public short getShort(String label) throws SQLException {
    return getShort(findColumn(label));
  }

  @Override
  public byte getByte(int column) throws SQLException {
    Object value = value(column);
    return value == null ? 0 : (byte) integer(value, Byte.MIN_VALUE, Byte.MAX_VALUE);
  }

  @Override
  public byte getByte(String label) throws SQLException {
    return getByte(findColumn(label));
  }

  @Override
  public double getDouble(int column) throws SQLException {
    Object value = value(column);
    return value == null ? 0 : decimal(value);
  }

  @Override
  public double getDouble(String label) throws SQLException {
    return getDouble(findColumn(label));
  }

  @Override
  public float getFloat(int column) throws SQLException {
    return (float) getDouble(column);
  }

  @Override
  public float getFloat(String label) throws SQLException {
    return getFloat(findColumn(label));
  }

  @Override
  public boolean getBoolean(int column) throws SQLException {
    Object value = value(column);
    return value != null && bool(value);
  }

  @Override
  public boolean getBoolean(String label) throws SQLException {
    return getBoolean(findColumn(label));
  }

  @Override
  public BigDecimal getBigDecimal(int column) throws SQLException {
    Object value = value(column);
    return value == null ? null : bigDecimal(value);
  }

  @Override
  public BigDecimal getBigDecimal(String label) throws SQLException {
    return getBigDecimal(findColumn(label));
  }

  // ---- conversions ----

  private static String text(Object value) {
    return value.toString();
  }

  private static long integer(Object value, long min, long max) throws SQLException {
    long result;
    switch (value) {
      case Long l -> result = l;
      case Boolean b -> result = b ? 1 : 0;
      case Double d -> {
        if (d.isNaN() || d < min || d > max) {
          throw outOfRange(value);
        }
        result = d.longValue();
      }
      default -> result = parseLong(value.toString());
    }
    if (result < min || result > max) {
      throw outOfRange(value);
    }
    return result;
  }

  private static long parseLong(String text) throws SQLException {
    try {
      return Long.parseLong(text.trim());
    } catch (NumberFormatException e) {
      throw new SQLException("not an integer: " + text, Errors.BAD_VALUE, e);
    }
  }

  private static double decimal(Object value) throws SQLException {
    return switch (value) {
      case Double d -> d;
      case Long l -> l.doubleValue();
      case Boolean b -> b ? 1 : 0;
      default -> {
        try {
          yield Double.parseDouble(value.toString().trim());
        } catch (NumberFormatException e) {
          throw new SQLException("not a number: " + value, Errors.BAD_VALUE, e);
        }
      }
    };
  }

  private static boolean bool(Object value) throws SQLException {
    return switch (value) {
      case Boolean b -> b;
      case Long l -> l != 0;
      case Double d -> d != 0;
      default -> {
        String text = value.toString().trim().toLowerCase(Locale.ROOT);
        if (text.equals("true") || text.equals("1")) {
          yield true;
        }
        if (text.equals("false") || text.equals("0")) {
          yield false;
        }
        throw new SQLException("not a boolean: " + value, Errors.BAD_VALUE);
      }
    };
  }

  private static BigDecimal bigDecimal(Object value) throws SQLException {
    return switch (value) {
      case Long l -> BigDecimal.valueOf(l);
      case Double d -> {
        if (d.isNaN() || d.isInfinite()) {
          throw new SQLException("not a finite number: " + d, Errors.BAD_VALUE);
        }
        yield BigDecimal.valueOf(d);
      }
      default -> {
        try {
          yield new BigDecimal(value.toString().trim());
        } catch (NumberFormatException e) {
          throw new SQLException("not a number: " + value, Errors.BAD_VALUE, e);
        }
      }
    };
  }

  private static SQLException outOfRange(Object value) {
    return new SQLException("value out of range: " + value, Errors.OUT_OF_RANGE);
  }
}
