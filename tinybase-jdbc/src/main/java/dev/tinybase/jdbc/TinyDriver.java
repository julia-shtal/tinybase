package dev.tinybase.jdbc;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * The JDBC driver. The URL is {@code jdbc:tinybase:<file>}; the file is created if it does not
 * exist. Several connections to one file share one open database.
 */
public final class TinyDriver implements Driver {

  static final String PREFIX = "jdbc:tinybase:";
  static final int MAJOR = 0;
  static final int MINOR = 1;

  static {
    try {
      DriverManager.registerDriver(new TinyDriver());
    } catch (SQLException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @Override
  public Connection connect(String url, Properties info) throws SQLException {
    if (!acceptsURL(url)) {
      return null;
    }
    String name = url.substring(PREFIX.length());
    if (name.isEmpty()) {
      throw new SQLException("the URL has no file: " + url, Errors.CONNECT_FAILED);
    }
    Path file;
    try {
      file = Path.of(name).toAbsolutePath().normalize();
    } catch (InvalidPathException e) {
      throw new SQLException("bad file name in " + url, Errors.CONNECT_FAILED, e);
    }
    try {
      return new TinyConnection(url, file, SharedDatabases.acquire(file));
    } catch (RuntimeException e) {
      SQLException failure = Errors.of(e);
      throw new SQLException(
          "cannot open " + file + ": " + failure.getMessage(), Errors.CONNECT_FAILED, e);
    }
  }

  @Override
  public boolean acceptsURL(String url) {
    return url != null && url.startsWith(PREFIX);
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
    return new DriverPropertyInfo[0];
  }

  @Override
  public int getMajorVersion() {
    return MAJOR;
  }

  @Override
  public int getMinorVersion() {
    return MINOR;
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException("the driver does not use java.util.logging");
  }
}
