package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.bind.Binder;
import dev.tinybase.sql.bind.BoundStatement;
import dev.tinybase.sql.parser.Parser;
import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.Pager;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Runs SQL against a database file: parse, bind against the persistent catalog, then execute. One
 * statement runs at a time. Changes are written to the file when the engine is closed or {@link
 * #flush()} is called; there is no transaction support or crash safety until the WAL exists.
 */
public final class Engine implements AutoCloseable {

  /**
   * Tuning knobs.
   *
   * @param bufferFrames number of 4 KiB frames in the buffer pool
   * @param sortMemoryBytes memory ORDER BY may use before it sorts in runs on disk
   */
  public record Options(int bufferFrames, long sortMemoryBytes) {
    public static Options defaults() {
      return new Options(1024, 16L << 20);
    }
  }

  private final Pager pager;
  private final BufferPool pool;
  private final PersistentCatalog catalog;
  private final Options options;
  private final Path tempDir;
  private boolean closed;

  private Engine(Pager pager, BufferPool pool, PersistentCatalog catalog, Options options) {
    this.pager = pager;
    this.pool = pool;
    this.catalog = catalog;
    this.options = options;
    this.tempDir = Path.of(System.getProperty("java.io.tmpdir"));
  }

  public static Engine open(Path file) {
    return open(file, Options.defaults());
  }

  public static Engine open(Path file, Options options) {
    Pager pager = Pager.open(file);
    try {
      BufferPool pool = new BufferPool(pager, options.bufferFrames());
      return new Engine(pager, pool, new PersistentCatalog(pool, pager), options);
    } catch (RuntimeException e) {
      pager.close();
      throw e;
    }
  }

  /**
   * Runs one statement. {@code ?} parameters are filled from {@code params} in order; values may be
   * {@code Long}, {@code Integer}, {@code Double}, {@code String}, {@code Boolean} or null.
   */
  public synchronized Result execute(String sql, Object... params) {
    return execute(Parser.parse(sql), params);
  }

  /** Runs every statement of a script and returns their results in order. */
  public synchronized List<Result> executeScript(String sql) {
    List<Result> results = new ArrayList<>();
    for (Statement statement : Parser.parseScript(sql)) {
      results.add(execute(statement, new Object[0]));
    }
    return results;
  }

  /** Writes all changed pages and syncs the file. */
  public synchronized void flush() {
    pool.flushAll();
    pager.sync();
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      flush();
    } finally {
      pager.close();
    }
  }

  private Result execute(Statement statement, Object[] params) {
    BoundStatement bound = new Binder(catalog).bind(statement);
    try {
      return run(bound, params);
    } catch (ArithmeticException e) {
      throw new SqlExecutionException("integer overflow", e);
    }
  }

  private Result run(BoundStatement bound, Object[] params) {
    return switch (bound) {
      case BoundStatement.Select s -> select(s, params);
      case BoundStatement.Insert s -> Result.ofCount(new Dml(catalog, params).insert(s));
      case BoundStatement.Update s -> Result.ofCount(new Dml(catalog, params).update(s));
      case BoundStatement.Delete s -> Result.ofCount(new Dml(catalog, params).delete(s));
      case BoundStatement.CreateTable s -> {
        if (catalog.table(s.schema().name()).isEmpty()) {
          catalog.createTable(s.schema());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.CreateIndex s -> {
        if (catalog.index(s.index().name()).isEmpty()) {
          catalog.createIndex(s.index());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.DropTable s -> {
        if (s.schema() != null) {
          catalog.dropTable(s.name());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.DropIndex s -> {
        if (s.index() != null) {
          if (catalog.indexInfo(s.name()).isConstraint()) {
            throw new SqlExecutionException(
                "index '" + s.name() + "' belongs to a UNIQUE constraint and cannot be dropped");
          }
          catalog.dropIndex(s.name());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.Transaction s ->
          throw new SqlExecutionException(s.action() + " is not supported yet (milestone 5)");
      case BoundStatement.Explain s ->
          throw new SqlExecutionException("EXPLAIN is not supported yet (milestone 6)");
      case BoundStatement.Analyze s ->
          throw new SqlExecutionException("ANALYZE is not supported yet (milestone 6)");
    };
  }

  private Result select(BoundStatement.Select select, Object[] params) {
    SelectPlanner.Plan plan =
        new SelectPlanner(catalog, params, options.sortMemoryBytes(), tempDir).plan(select);
    List<Object[]> rows = new ArrayList<>();
    plan.root().open();
    try {
      Object[] row;
      while ((row = plan.root().next()) != null) {
        rows.add(row.length == plan.width() ? row : Arrays.copyOf(row, plan.width()));
      }
    } finally {
      plan.root().close();
    }
    return Result.ofRows(plan.names(), rows);
  }

  /** Checks that every tree is well formed and every index matches its table; for tests. */
  public synchronized void verifyIntegrity() {
    IntegrityCheck.run(catalog);
  }
}
