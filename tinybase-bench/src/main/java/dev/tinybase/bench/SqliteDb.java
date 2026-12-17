package dev.tinybase.bench;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** SQLite through JDBC, in WAL mode with {@code synchronous = FULL}. */
final class SqliteDb implements Db {

  private final Connection connection;
  private final List<PreparedStatement> prepared = new ArrayList<>();

  SqliteDb(Path file) {
    try {
      connection = DriverManager.getConnection("jdbc:sqlite:" + file);
      try (Statement s = connection.createStatement()) {
        s.execute("PRAGMA journal_mode = WAL");
        s.execute("PRAGMA synchronous = FULL");
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void execute(String sql) {
    try (Statement s = connection.createStatement()) {
      s.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public Prepared prepare(String sql) {
    PreparedStatement statement = track(sql);
    return params -> {
      try {
        for (int i = 0; i < params.length; i++) {
          statement.setObject(i + 1, params[i]);
        }
        if (!statement.execute()) {
          return statement.getUpdateCount();
        }
        long sum = 0;
        try (ResultSet rs = statement.getResultSet()) {
          int columns = rs.getMetaData().getColumnCount();
          while (rs.next()) {
            for (int c = 1; c <= columns; c++) {
              sum += Db.number(rs.getObject(c));
            }
          }
        }
        return sum;
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    };
  }

  /** Prepares a statement that {@link #close} will close. */
  private PreparedStatement track(String sql) {
    try {
      PreparedStatement statement = connection.prepareStatement(sql);
      prepared.add(statement);
      return statement;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void begin() {
    try {
      connection.setAutoCommit(false);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void commit() {
    try {
      connection.commit();
      connection.setAutoCommit(true);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    try {
      for (PreparedStatement statement : prepared) {
        statement.close();
      }
      connection.close();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }
}
