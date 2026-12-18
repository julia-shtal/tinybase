package dev.tinybase.jdbc;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;

/**
 * Throws {@link SQLFeatureNotSupportedException} for each method that TinyBase does not implement.
 */
abstract class ResultSetMetaDataBase implements java.sql.ResultSetMetaData {

  @Override
  public java.lang.String getCatalogName(int p0) throws SQLException {
    throw unsupported("getCatalogName");
  }

  @Override
  public java.lang.String getColumnClassName(int p0) throws SQLException {
    throw unsupported("getColumnClassName");
  }

  @Override
  public int getColumnCount() throws SQLException {
    throw unsupported("getColumnCount");
  }

  @Override
  public int getColumnDisplaySize(int p0) throws SQLException {
    throw unsupported("getColumnDisplaySize");
  }

  @Override
  public java.lang.String getColumnLabel(int p0) throws SQLException {
    throw unsupported("getColumnLabel");
  }

  @Override
  public java.lang.String getColumnName(int p0) throws SQLException {
    throw unsupported("getColumnName");
  }

  @Override
  public int getColumnType(int p0) throws SQLException {
    throw unsupported("getColumnType");
  }

  @Override
  public java.lang.String getColumnTypeName(int p0) throws SQLException {
    throw unsupported("getColumnTypeName");
  }

  @Override
  public int getPrecision(int p0) throws SQLException {
    throw unsupported("getPrecision");
  }

  @Override
  public int getScale(int p0) throws SQLException {
    throw unsupported("getScale");
  }

  @Override
  public java.lang.String getSchemaName(int p0) throws SQLException {
    throw unsupported("getSchemaName");
  }

  @Override
  public java.lang.String getTableName(int p0) throws SQLException {
    throw unsupported("getTableName");
  }

  @Override
  public boolean isAutoIncrement(int p0) throws SQLException {
    throw unsupported("isAutoIncrement");
  }

  @Override
  public boolean isCaseSensitive(int p0) throws SQLException {
    throw unsupported("isCaseSensitive");
  }

  @Override
  public boolean isCurrency(int p0) throws SQLException {
    throw unsupported("isCurrency");
  }

  @Override
  public boolean isDefinitelyWritable(int p0) throws SQLException {
    throw unsupported("isDefinitelyWritable");
  }

  @Override
  public int isNullable(int p0) throws SQLException {
    throw unsupported("isNullable");
  }

  @Override
  public boolean isReadOnly(int p0) throws SQLException {
    throw unsupported("isReadOnly");
  }

  @Override
  public boolean isSearchable(int p0) throws SQLException {
    throw unsupported("isSearchable");
  }

  @Override
  public boolean isSigned(int p0) throws SQLException {
    throw unsupported("isSigned");
  }

  @Override
  public boolean isWritable(int p0) throws SQLException {
    throw unsupported("isWritable");
  }

  @Override
  public <T> T unwrap(Class<T> type) throws SQLException {
    if (type.isInstance(this)) {
      return type.cast(this);
    }
    throw new SQLException("not a wrapper for " + type.getName());
  }

  @Override
  public boolean isWrapperFor(Class<?> type) {
    return type.isInstance(this);
  }

  private static SQLFeatureNotSupportedException unsupported(String method) {
    return new SQLFeatureNotSupportedException(method + " is not supported");
  }
}
