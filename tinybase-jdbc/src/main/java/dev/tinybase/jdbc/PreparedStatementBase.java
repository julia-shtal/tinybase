package dev.tinybase.jdbc;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;

/**
 * Throws {@link SQLFeatureNotSupportedException} for each method that TinyBase does not implement.
 */
abstract class PreparedStatementBase extends TinyStatement implements java.sql.PreparedStatement {

  PreparedStatementBase(TinyConnection connection, int resultSetType) {
    super(connection, resultSetType);
  }

  @Override
  public void addBatch() throws SQLException {
    throw unsupported("addBatch");
  }

  @Override
  public void clearParameters() throws SQLException {
    throw unsupported("clearParameters");
  }

  @Override
  public boolean execute() throws SQLException {
    throw unsupported("execute");
  }

  @Override
  public java.sql.ResultSet executeQuery() throws SQLException {
    throw unsupported("executeQuery");
  }

  @Override
  public int executeUpdate() throws SQLException {
    throw unsupported("executeUpdate");
  }

  @Override
  public java.sql.ResultSetMetaData getMetaData() throws SQLException {
    throw unsupported("getMetaData");
  }

  @Override
  public java.sql.ParameterMetaData getParameterMetaData() throws SQLException {
    throw unsupported("getParameterMetaData");
  }

  @Override
  public void setArray(int p0, java.sql.Array p1) throws SQLException {
    throw unsupported("setArray");
  }

  @Override
  public void setAsciiStream(int p0, java.io.InputStream p1, int p2) throws SQLException {
    throw unsupported("setAsciiStream");
  }

  @Override
  public void setAsciiStream(int p0, java.io.InputStream p1, long p2) throws SQLException {
    throw unsupported("setAsciiStream");
  }

  @Override
  public void setAsciiStream(int p0, java.io.InputStream p1) throws SQLException {
    throw unsupported("setAsciiStream");
  }

  @Override
  public void setBigDecimal(int p0, java.math.BigDecimal p1) throws SQLException {
    throw unsupported("setBigDecimal");
  }

  @Override
  public void setBinaryStream(int p0, java.io.InputStream p1, int p2) throws SQLException {
    throw unsupported("setBinaryStream");
  }

  @Override
  public void setBinaryStream(int p0, java.io.InputStream p1, long p2) throws SQLException {
    throw unsupported("setBinaryStream");
  }

  @Override
  public void setBinaryStream(int p0, java.io.InputStream p1) throws SQLException {
    throw unsupported("setBinaryStream");
  }

  @Override
  public void setBlob(int p0, java.io.InputStream p1, long p2) throws SQLException {
    throw unsupported("setBlob");
  }

  @Override
  public void setBlob(int p0, java.io.InputStream p1) throws SQLException {
    throw unsupported("setBlob");
  }

  @Override
  public void setBlob(int p0, java.sql.Blob p1) throws SQLException {
    throw unsupported("setBlob");
  }

  @Override
  public void setBoolean(int p0, boolean p1) throws SQLException {
    throw unsupported("setBoolean");
  }

  @Override
  public void setByte(int p0, byte p1) throws SQLException {
    throw unsupported("setByte");
  }

  @Override
  public void setBytes(int p0, byte[] p1) throws SQLException {
    throw unsupported("setBytes");
  }

  @Override
  public void setCharacterStream(int p0, java.io.Reader p1, int p2) throws SQLException {
    throw unsupported("setCharacterStream");
  }

  @Override
  public void setCharacterStream(int p0, java.io.Reader p1, long p2) throws SQLException {
    throw unsupported("setCharacterStream");
  }

  @Override
  public void setCharacterStream(int p0, java.io.Reader p1) throws SQLException {
    throw unsupported("setCharacterStream");
  }

  @Override
  public void setClob(int p0, java.io.Reader p1, long p2) throws SQLException {
    throw unsupported("setClob");
  }

  @Override
  public void setClob(int p0, java.io.Reader p1) throws SQLException {
    throw unsupported("setClob");
  }

  @Override
  public void setClob(int p0, java.sql.Clob p1) throws SQLException {
    throw unsupported("setClob");
  }

  @Override
  public void setDate(int p0, java.sql.Date p1, java.util.Calendar p2) throws SQLException {
    throw unsupported("setDate");
  }

  @Override
  public void setDate(int p0, java.sql.Date p1) throws SQLException {
    throw unsupported("setDate");
  }

  @Override
  public void setDouble(int p0, double p1) throws SQLException {
    throw unsupported("setDouble");
  }

  @Override
  public void setFloat(int p0, float p1) throws SQLException {
    throw unsupported("setFloat");
  }

  @Override
  public void setInt(int p0, int p1) throws SQLException {
    throw unsupported("setInt");
  }

  @Override
  public void setLong(int p0, long p1) throws SQLException {
    throw unsupported("setLong");
  }

  @Override
  public void setNCharacterStream(int p0, java.io.Reader p1, long p2) throws SQLException {
    throw unsupported("setNCharacterStream");
  }

  @Override
  public void setNCharacterStream(int p0, java.io.Reader p1) throws SQLException {
    throw unsupported("setNCharacterStream");
  }

  @Override
  public void setNClob(int p0, java.io.Reader p1, long p2) throws SQLException {
    throw unsupported("setNClob");
  }

  @Override
  public void setNClob(int p0, java.io.Reader p1) throws SQLException {
    throw unsupported("setNClob");
  }

  @Override
  public void setNClob(int p0, java.sql.NClob p1) throws SQLException {
    throw unsupported("setNClob");
  }

  @Override
  public void setNString(int p0, java.lang.String p1) throws SQLException {
    throw unsupported("setNString");
  }

  @Override
  public void setNull(int p0, int p1, java.lang.String p2) throws SQLException {
    throw unsupported("setNull");
  }

  @Override
  public void setNull(int p0, int p1) throws SQLException {
    throw unsupported("setNull");
  }

  @Override
  public void setObject(int p0, java.lang.Object p1, int p2, int p3) throws SQLException {
    throw unsupported("setObject");
  }

  @Override
  public void setObject(int p0, java.lang.Object p1, int p2) throws SQLException {
    throw unsupported("setObject");
  }

  @Override
  public void setObject(int p0, java.lang.Object p1) throws SQLException {
    throw unsupported("setObject");
  }

  @Override
  public void setRef(int p0, java.sql.Ref p1) throws SQLException {
    throw unsupported("setRef");
  }

  @Override
  public void setRowId(int p0, java.sql.RowId p1) throws SQLException {
    throw unsupported("setRowId");
  }

  @Override
  public void setSQLXML(int p0, java.sql.SQLXML p1) throws SQLException {
    throw unsupported("setSQLXML");
  }

  @Override
  public void setShort(int p0, short p1) throws SQLException {
    throw unsupported("setShort");
  }

  @Override
  public void setString(int p0, java.lang.String p1) throws SQLException {
    throw unsupported("setString");
  }

  @Override
  public void setTime(int p0, java.sql.Time p1, java.util.Calendar p2) throws SQLException {
    throw unsupported("setTime");
  }

  @Override
  public void setTime(int p0, java.sql.Time p1) throws SQLException {
    throw unsupported("setTime");
  }

  @Override
  public void setTimestamp(int p0, java.sql.Timestamp p1, java.util.Calendar p2)
      throws SQLException {
    throw unsupported("setTimestamp");
  }

  @Override
  public void setTimestamp(int p0, java.sql.Timestamp p1) throws SQLException {
    throw unsupported("setTimestamp");
  }

  @Override
  public void setURL(int p0, java.net.URL p1) throws SQLException {
    throw unsupported("setURL");
  }

  @Deprecated
  @Override
  public void setUnicodeStream(int p0, java.io.InputStream p1, int p2) throws SQLException {
    throw unsupported("setUnicodeStream");
  }

  private static SQLFeatureNotSupportedException unsupported(String method) {
    return new SQLFeatureNotSupportedException(method + " is not supported");
  }
}
