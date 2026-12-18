package dev.tinybase.jdbc;

import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.exec.Result;
import java.sql.SQLException;
import java.sql.Types;

/**
 * Column names and types of a result. The type is the type of the SQL expression, so it is known
 * even when there are no rows. Nothing is reported about nullability, tables or precision.
 */
final class TinyResultSetMetaData extends ResultSetMetaDataBase {

  private final Result result;

  TinyResultSetMetaData(Result result) {
    this.result = result;
  }

  private SqlType type(int column) throws SQLException {
    if (column < 1 || column > result.columns().size()) {
      throw new SQLException("column " + column + " does not exist", Errors.OUT_OF_RANGE);
    }
    return result.types().get(column - 1);
  }

  @Override
  public int getColumnCount() {
    return result.columns().size();
  }

  @Override
  public String getColumnLabel(int column) throws SQLException {
    type(column);
    return result.columns().get(column - 1);
  }

  @Override
  public String getColumnName(int column) throws SQLException {
    return getColumnLabel(column);
  }

  @Override
  public int getColumnType(int column) throws SQLException {
    return switch (type(column)) {
      case INT -> Types.BIGINT;
      case DOUBLE -> Types.DOUBLE;
      case TEXT -> Types.VARCHAR;
      case BOOL -> Types.BOOLEAN;
      case UNKNOWN -> Types.NULL;
    };
  }

  @Override
  public String getColumnTypeName(int column) throws SQLException {
    return switch (type(column)) {
      case INT -> "BIGINT";
      case DOUBLE -> "DOUBLE";
      case TEXT -> "VARCHAR";
      case BOOL -> "BOOLEAN";
      case UNKNOWN -> "NULL";
    };
  }

  @Override
  public String getColumnClassName(int column) throws SQLException {
    return switch (type(column)) {
      case INT -> Long.class.getName();
      case DOUBLE -> Double.class.getName();
      case TEXT -> String.class.getName();
      case BOOL -> Boolean.class.getName();
      case UNKNOWN -> Object.class.getName();
    };
  }

  @Override
  public int getColumnDisplaySize(int column) throws SQLException {
    return switch (type(column)) {
      case INT -> 20;
      case DOUBLE -> 24;
      case BOOL -> 5;
      case TEXT, UNKNOWN -> 65535;
    };
  }

  @Override
  public int isNullable(int column) throws SQLException {
    type(column);
    return columnNullableUnknown;
  }

  @Override
  public boolean isSigned(int column) throws SQLException {
    return type(column).isNumeric();
  }

  @Override
  public boolean isCaseSensitive(int column) throws SQLException {
    return type(column) == SqlType.TEXT;
  }

  @Override
  public boolean isAutoIncrement(int column) throws SQLException {
    type(column);
    return false;
  }

  @Override
  public boolean isSearchable(int column) throws SQLException {
    type(column);
    return true;
  }

  @Override
  public boolean isCurrency(int column) throws SQLException {
    type(column);
    return false;
  }

  @Override
  public boolean isReadOnly(int column) throws SQLException {
    type(column);
    return true;
  }

  @Override
  public boolean isWritable(int column) throws SQLException {
    type(column);
    return false;
  }

  @Override
  public boolean isDefinitelyWritable(int column) throws SQLException {
    type(column);
    return false;
  }

  @Override
  public int getPrecision(int column) throws SQLException {
    type(column);
    return 0;
  }

  @Override
  public int getScale(int column) throws SQLException {
    type(column);
    return 0;
  }

  @Override
  public String getTableName(int column) throws SQLException {
    type(column);
    return "";
  }

  @Override
  public String getSchemaName(int column) throws SQLException {
    type(column);
    return "";
  }

  @Override
  public String getCatalogName(int column) throws SQLException {
    type(column);
    return "";
  }
}
