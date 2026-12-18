package dev.tinybase.api;

import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.sql.exec.Engine;
import dev.tinybase.sql.exec.Result;
import dev.tinybase.sql.exec.SqlExecutionException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

/**
 * An open database file.
 *
 * <pre>{@code
 * try (Database db = Database.open(Path.of("shop.tbdb"))) {
 *   db.execute("CREATE TABLE item (id INT PRIMARY KEY, name TEXT)");
 *   PreparedStatement insert = db.prepare("INSERT INTO item VALUES (?, ?)");
 *   insert.execute(1L, "pen");
 *   Result r = db.execute("SELECT name FROM item WHERE id = ?", 1L);
 * }
 * }</pre>
 *
 * <p>Every statement is its own transaction unless it runs inside {@link #inTransaction}. A
 * database may be shared between threads: queries run in parallel, writes and transactions are
 * exclusive. Parameters ({@code ?}) may be {@code Long}, {@code Integer}, {@code Double}, {@code
 * String}, {@code Boolean} or null.
 */
public final class Database implements AutoCloseable {

  private final Engine engine;

  private Database(Engine engine) {
    this.engine = engine;
  }

  /** Opens the file, creating it if needed and recovering from the log of an unclean shutdown. */
  public static Database open(Path file) {
    return new Database(Engine.open(file));
  }

  public static Database open(Path file, Engine.Options options) {
    return new Database(Engine.open(file, options));
  }

  /** Runs one statement. */
  public Result execute(String sql, Object... params) {
    return engine.execute(sql, params);
  }

  /** Runs a statement that was parsed earlier, for callers that need its kind as well. */
  public Result execute(Statement statement, Object... params) {
    return engine.execute(statement, params);
  }

  /** The result columns of a statement without running it; see {@link Engine#describe}. */
  public Result describe(Statement statement) {
    return engine.describe(statement);
  }

  /** Parses one statement now so that it can be run many times without parsing again. */
  public PreparedStatement prepare(String sql) {
    return new PreparedStatement(engine, sql);
  }

  /** Runs every statement of a script, for example a schema file, and returns their results. */
  public List<Result> executeScript(String sql) {
    return engine.executeScript(sql);
  }

  /**
   * Runs {@code work} in one transaction on the calling thread: it commits when {@code work}
   * returns and rolls back when it throws. Statements inside use this database as usual.
   */
  public <T> T inTransaction(Supplier<T> work) {
    engine.execute("BEGIN");
    T result;
    try {
      result = work.get();
    } catch (RuntimeException | Error e) {
      rollbackAfter(e);
      throw e;
    }
    try {
      engine.execute("COMMIT");
    } catch (RuntimeException | Error e) {
      rollbackAfter(e);
      throw e;
    }
    return result;
  }

  /** Like {@link #inTransaction(Supplier)} for work without a result. */
  public void inTransaction(Runnable work) {
    inTransaction(
        () -> {
          work.run();
          return null;
        });
  }

  private void rollbackAfter(Throwable failure) {
    try {
      engine.execute("ROLLBACK");
    } catch (SqlExecutionException e) {
      // The engine already rolled back (for example when the buffer pool was exhausted).
      failure.addSuppressed(e);
    }
  }

  /** Whether the calling thread has a transaction open (see {@link #inTransaction}). */
  public boolean hasOpenTransaction() {
    return engine.hasOpenTransaction();
  }

  /** The definitions of all tables. */
  public List<TableSchema> tables() {
    return engine.tables();
  }

  /** The definitions of the indexes made with CREATE INDEX; UNIQUE constraints are in the table. */
  public List<IndexSchema> indexes() {
    return engine.indexes();
  }

  /** Writes all changes to the data file and empties the log. */
  public void checkpoint() {
    engine.checkpoint();
  }

  @Override
  public void close() {
    engine.close();
  }
}
