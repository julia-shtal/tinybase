package dev.tinybase.jdbc;

import dev.tinybase.api.Database;
import java.nio.file.Path;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * A connection to a TinyBase file.
 *
 * <p>In auto-commit mode every statement runs on the calling thread and is its own transaction.
 * After {@code setAutoCommit(false)} a transaction begins with the next statement and ends with
 * {@link #commit()} or {@link #rollback()}. The engine ties a transaction to the thread that began
 * it, while JDBC lets a connection be used by different threads one after another, so in this mode
 * all statements run on one thread owned by the connection. The engine allows one writer at a time
 * and a transaction holds that role, so other writers wait until it ends (readers do not). After
 * {@code setReadOnly(true)} the transaction is a {@code BEGIN READ ONLY} one instead: it reads one
 * snapshot, holds no writer role and rejects writes. In auto-commit mode the flag is only a hint.
 */
final class TinyConnection extends ConnectionBase {

  private static final AtomicInteger IDS = new AtomicInteger();

  private final String url;
  private final Path file;
  private final Database database;
  private final int id = IDS.incrementAndGet();
  private boolean autoCommit = true;
  private int isolation = TRANSACTION_READ_COMMITTED;
  private boolean readOnly;
  private boolean closed;
  private ExecutorService worker;

  TinyConnection(String url, Path file, Database database) {
    this.url = url;
    this.file = file;
    this.database = database;
  }

  String url() {
    return url;
  }

  /** Runs {@code work} against the database on the thread this connection requires. */
  synchronized <T> T call(Supplier<T> work) throws SQLException {
    checkOpen();
    if (autoCommit) {
      try {
        return work.get();
      } catch (RuntimeException e) {
        throw Errors.of(e);
      }
    }
    String begin = readOnly ? "BEGIN READ ONLY" : "BEGIN";
    return onWorker(
        () -> {
          if (!database.hasOpenTransaction()) {
            database.execute(begin);
          }
          return work.get();
        });
  }

  private <T> T onWorker(Supplier<T> work) throws SQLException {
    if (worker == null) {
      worker =
          Executors.newSingleThreadExecutor(
              task -> {
                Thread thread = new Thread(task, "tinybase-jdbc-" + id);
                thread.setDaemon(true);
                return thread;
              });
    }
    try {
      return worker.submit(work::get).get();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException failure) {
        throw Errors.of(failure);
      }
      throw new SQLException(e.getCause().toString(), Errors.GENERAL, e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SQLException("interrupted while waiting for the database", Errors.GENERAL, e);
    }
  }

  private void endTransaction(String statement) throws SQLException {
    if (worker != null) {
      onWorker(
          () -> {
            if (database.hasOpenTransaction()) {
              database.execute(statement);
            }
            return null;
          });
    }
  }

  void checkOpen() throws SQLException {
    if (closed) {
      throw Errors.closed("the connection");
    }
  }

  Database database() {
    return database;
  }

  @Override
  public synchronized void setAutoCommit(boolean autoCommit) throws SQLException {
    checkOpen();
    if (autoCommit && !this.autoCommit) {
      endTransaction("COMMIT");
    }
    this.autoCommit = autoCommit;
  }

  @Override
  public synchronized boolean getAutoCommit() throws SQLException {
    checkOpen();
    return autoCommit;
  }

  @Override
  public synchronized void commit() throws SQLException {
    checkOpen();
    requireManualCommit("commit");
    endTransaction("COMMIT");
  }

  @Override
  public synchronized void rollback() throws SQLException {
    checkOpen();
    requireManualCommit("rollback");
    endTransaction("ROLLBACK");
  }

  private void requireManualCommit(String action) throws SQLException {
    if (autoCommit) {
      throw new SQLException(action + " is not allowed in auto-commit mode", Errors.INVALID_STATE);
    }
  }

  @Override
  public synchronized void close() throws SQLException {
    if (closed) {
      return;
    }
    try {
      endTransaction("ROLLBACK");
    } finally {
      closed = true;
      if (worker != null) {
        worker.shutdown();
      }
      try {
        SharedDatabases.release(file);
      } catch (RuntimeException e) {
        throw Errors.of(e);
      }
    }
  }

  @Override
  public synchronized boolean isClosed() {
    return closed;
  }

  @Override
  public boolean isValid(int timeout) throws SQLException {
    if (timeout < 0) {
      throw new SQLException("timeout must not be negative", Errors.GENERAL);
    }
    return !isClosed();
  }

  @Override
  public Statement createStatement() throws SQLException {
    return createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
  }

  @Override
  public Statement createStatement(int type, int concurrency) throws SQLException {
    checkResultSetKind(type, concurrency);
    return new TinyStatement(this, type);
  }

  @Override
  public Statement createStatement(int type, int concurrency, int holdability) throws SQLException {
    return createStatement(type, concurrency);
  }

  @Override
  public PreparedStatement prepareStatement(String sql) throws SQLException {
    return prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
  }

  @Override
  public PreparedStatement prepareStatement(String sql, int type, int concurrency)
      throws SQLException {
    checkResultSetKind(type, concurrency);
    return new TinyPreparedStatement(this, type, sql);
  }

  @Override
  public PreparedStatement prepareStatement(String sql, int type, int concurrency, int holdability)
      throws SQLException {
    return prepareStatement(sql, type, concurrency);
  }

  @Override
  public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
    if (autoGeneratedKeys != Statement.NO_GENERATED_KEYS) {
      throw new SQLFeatureNotSupportedException("generated keys are not supported");
    }
    return prepareStatement(sql);
  }

  private void checkResultSetKind(int type, int concurrency) throws SQLException {
    checkOpen();
    if (type == ResultSet.TYPE_SCROLL_SENSITIVE) {
      throw new SQLFeatureNotSupportedException("scroll-sensitive result sets are not supported");
    }
    if (concurrency != ResultSet.CONCUR_READ_ONLY) {
      throw new SQLFeatureNotSupportedException("updatable result sets are not supported");
    }
  }

  @Override
  public DatabaseMetaData getMetaData() throws SQLException {
    checkOpen();
    return new TinyDatabaseMetaData(this);
  }

  @Override
  public String nativeSQL(String sql) {
    return sql;
  }

  @Override
  public synchronized void setReadOnly(boolean readOnly) throws SQLException {
    checkOpen();
    if (readOnly != this.readOnly && worker != null && onWorker(database::hasOpenTransaction)) {
      throw new SQLException("cannot change read-only mode in a transaction", Errors.GENERAL);
    }
    this.readOnly = readOnly;
  }

  @Override
  public synchronized boolean isReadOnly() throws SQLException {
    checkOpen();
    return readOnly;
  }

  /** Client info is accepted and dropped: there is no server to tell it to. */
  @Override
  public void setClientInfo(String name, String value) {}

  @Override
  public void setClientInfo(Properties properties) {}

  @Override
  public Properties getClientInfo() throws SQLException {
    checkOpen();
    return new Properties();
  }

  @Override
  public String getClientInfo(String name) throws SQLException {
    checkOpen();
    return null;
  }

  @Override
  public void setCatalog(String catalog) throws SQLException {
    checkOpen();
  }

  @Override
  public String getCatalog() throws SQLException {
    checkOpen();
    return null;
  }

  @Override
  public void setSchema(String schema) throws SQLException {
    checkOpen();
  }

  @Override
  public String getSchema() throws SQLException {
    checkOpen();
    return null;
  }

  @Override
  public void setTransactionIsolation(int level) throws SQLException {
    checkOpen();
    if (level != TRANSACTION_READ_COMMITTED && level != TRANSACTION_SERIALIZABLE) {
      throw new SQLFeatureNotSupportedException(
          "only TRANSACTION_READ_COMMITTED and TRANSACTION_SERIALIZABLE are supported");
    }
    isolation = level;
  }

  @Override
  public int getTransactionIsolation() throws SQLException {
    checkOpen();
    return isolation;
  }

  @Override
  public void setHoldability(int holdability) throws SQLException {
    checkOpen();
  }

  @Override
  public int getHoldability() throws SQLException {
    checkOpen();
    return ResultSet.HOLD_CURSORS_OVER_COMMIT;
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
}
