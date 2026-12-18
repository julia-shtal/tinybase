package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.bind.Binder;
import dev.tinybase.sql.bind.BoundExpr;
import dev.tinybase.sql.bind.BoundStatement;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.sql.parser.Parser;
import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.Pager;
import dev.tinybase.storage.StorageException;
import dev.tinybase.storage.Wal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Runs SQL against a database file: parse, bind against the persistent catalog, then execute.
 *
 * <p>Every statement outside a transaction is its own transaction (autocommit): it is durable when
 * {@code execute} returns, and if it fails nothing of it remains. {@code BEGIN} opens a transaction
 * that spans statements until {@code COMMIT} or {@code ROLLBACK}; a statement that fails inside it
 * is undone on its own and the transaction continues, except when the storage layer fails (for
 * example because the transaction changed more pages than the buffer pool holds), which rolls the
 * whole transaction back.
 *
 * <p>Concurrency: many threads may share an engine. Queries run in parallel under a read lock;
 * writes take the write lock, and a transaction holds it from {@code BEGIN} to {@code COMMIT}, so
 * there is one writer at a time and readers never see uncommitted data. Transaction statements
 * belong to the thread that issued {@code BEGIN}.
 */
public final class Engine implements AutoCloseable {

  /**
   * Tuning knobs.
   *
   * @param bufferFrames number of 4 KiB frames in the buffer pool; a transaction can change at most
   *     this many pages
   * @param sortMemoryBytes memory ORDER BY may use before it sorts in runs on disk
   * @param syncOnCommit whether a commit waits until the log is on stable storage
   * @param checkpointBytes size of the log that triggers a checkpoint
   */
  public record Options(
      int bufferFrames, long sortMemoryBytes, boolean syncOnCommit, long checkpointBytes) {

    public Options(int bufferFrames, long sortMemoryBytes) {
      this(bufferFrames, sortMemoryBytes, true, 4L << 20);
    }

    public static Options defaults() {
      return new Options(1024, 16L << 20);
    }
  }

  private final Pager pager;
  private final Wal wal;
  private final BufferPool pool;
  private final PersistentCatalog catalog;
  private final Options options;
  private final Path tempDir;
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private boolean explicitTransaction;
  private boolean closed;

  private Engine(
      Pager pager, Wal wal, BufferPool pool, PersistentCatalog catalog, Options options) {
    this.pager = pager;
    this.wal = wal;
    this.pool = pool;
    this.catalog = catalog;
    this.options = options;
    this.tempDir = Path.of(System.getProperty("java.io.tmpdir"));
  }

  public static Engine open(Path file) {
    return open(file, Options.defaults());
  }

  /**
   * Opens the database, first replaying the committed transactions of its write-ahead log (the file
   * next to it with the suffix {@code -wal}) if the last run did not shut down cleanly.
   */
  public static Engine open(Path file, Options options) {
    Path walFile = file.resolveSibling(file.getFileName() + "-wal");
    Pager pager = Pager.open(file, walFile);
    Wal wal = null;
    BufferPool pool = null;
    try {
      wal = Wal.open(walFile, options.syncOnCommit());
      pool = new BufferPool(pager, options.bufferFrames());
      pool.attachWal(wal, options.checkpointBytes());
      boolean fresh = pager.catalogRoot() == 0;
      if (fresh) {
        pool.begin();
      }
      PersistentCatalog catalog = new PersistentCatalog(pool, pager);
      if (fresh) {
        pool.commit();
      }
      return new Engine(pager, wal, pool, catalog, options);
    } catch (RuntimeException e) {
      if (pool != null && pool.inTransaction()) {
        pool.rollback();
      }
      if (wal != null) {
        wal.close();
      }
      pager.close();
      throw e;
    }
  }

  /**
   * Runs one statement. {@code ?} parameters are filled from {@code params} in order; values may be
   * {@code Long}, {@code Integer}, {@code Double}, {@code String}, {@code Boolean} or null.
   */
  public Result execute(String sql, Object... params) {
    return execute(Parser.parse(sql), params);
  }

  /** Runs every statement of a script and returns their results in order. */
  public List<Result> executeScript(String sql) {
    List<Result> results = new ArrayList<>();
    for (Statement statement : Parser.parseScript(sql)) {
      results.add(execute(statement, new Object[0]));
    }
    return results;
  }

  /** Writes all changed pages to the data file and empties the log. */
  public void checkpoint() {
    lock.writeLock().lock();
    try {
      if (explicitTransaction) {
        throw new SqlExecutionException("cannot checkpoint inside a transaction");
      }
      pool.checkpoint();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** Rolls back an open transaction, checkpoints and closes the files. */
  @Override
  public void close() {
    lock.writeLock().lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      if (explicitTransaction) {
        explicitTransaction = false;
        try {
          abort();
        } finally {
          lock.writeLock().unlock();
        }
      }
      try {
        pool.checkpoint();
      } finally {
        wal.close();
        pager.close();
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** The definitions of all tables, in creation order. */
  public List<TableSchema> tables() {
    lock.readLock().lock();
    try {
      requireOpen();
      return catalog.allTables().stream().map(t -> t.schema).toList();
    } finally {
      lock.readLock().unlock();
    }
  }

  /** The definitions of the indexes made with CREATE INDEX; UNIQUE constraints are in the table. */
  public List<IndexSchema> indexes() {
    lock.readLock().lock();
    try {
      requireOpen();
      return catalog.allIndexes();
    } finally {
      lock.readLock().unlock();
    }
  }

  /** Checks that every tree is well formed and every index matches its table; for tests. */
  public void verifyIntegrity() {
    lock.readLock().lock();
    try {
      IntegrityCheck.run(catalog);
    } finally {
      lock.readLock().unlock();
    }
  }

  // ---- statements ----

  /**
   * Runs a statement that was parsed earlier, so a prepared statement parses its text only once.
   * Names are resolved on every call, so the statement sees schema changes made in between.
   */
  public Result execute(Statement statement, Object... params) {
    try {
      return switch (statement) {
        case Statement.Transaction t -> transaction(t);
        case Statement.Select s -> query(s, params);
        case Statement.Explain e -> query(e, params);
        default -> change(statement, params);
      };
    } catch (ArithmeticException e) {
      throw new SqlExecutionException("integer overflow", e);
    }
  }

  /**
   * The columns and their types that {@code statement} would return, without running it: a result
   * with no rows, and no columns for a statement that returns none. Names are resolved against the
   * current catalog, so an unknown table fails here as it would when the statement runs.
   */
  public Result describe(Statement statement) {
    lock.readLock().lock();
    try {
      requireOpen();
      return switch (statement) {
        case Statement.Select s -> {
          BoundStatement.Select bound = (BoundStatement.Select) new Binder(catalog).bind(s);
          yield Result.ofRows(
              bound.outputs().stream().map(BoundStatement.Output::name).toList(),
              bound.outputs().stream().map(o -> o.expr().type()).toList(),
              List.of());
        }
        case Statement.Explain e -> {
          new Binder(catalog).bind(e);
          yield Result.ofRows(List.of("plan"), List.of(SqlType.TEXT), List.of());
        }
        default -> Result.ofCount(0);
      };
    } finally {
      lock.readLock().unlock();
    }
  }

  private Result query(Statement statement, Object[] params) {
    lock.readLock().lock();
    try {
      requireOpen();
      return run(new Binder(catalog).bind(statement), params);
    } finally {
      lock.readLock().unlock();
    }
  }

  /** Runs a statement that may write, in its own transaction unless one is open. */
  private Result change(Statement statement, Object[] params) {
    lock.writeLock().lock();
    try {
      requireOpen();
      BoundStatement bound = new Binder(catalog).bind(statement);
      if (explicitTransaction) {
        return inTransaction(bound, params);
      }
      pool.begin();
      try {
        Result result = run(bound, params);
        pool.commit();
        return result;
      } catch (RuntimeException | Error e) {
        abort();
        throw e;
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  private Result inTransaction(BoundStatement bound, Object[] params) {
    try {
      return run(bound, params);
    } catch (StorageException e) {
      abort();
      explicitTransaction = false;
      lock.writeLock().unlock();
      throw new SqlExecutionException("transaction rolled back: " + e.getMessage(), e);
    }
  }

  private Result transaction(Statement.Transaction statement) {
    switch (statement.action()) {
      case BEGIN -> {
        lock.writeLock().lock();
        requireOpen();
        if (explicitTransaction) {
          lock.writeLock().unlock();
          throw new SqlExecutionException("a transaction is already open");
        }
        pool.begin();
        explicitTransaction = true;
      }
      case COMMIT -> {
        requireOwnTransaction();
        explicitTransaction = false;
        try {
          pool.commit();
        } catch (RuntimeException | Error e) {
          abort();
          throw e;
        } finally {
          lock.writeLock().unlock();
        }
      }
      case ROLLBACK -> {
        requireOwnTransaction();
        explicitTransaction = false;
        try {
          abort();
        } finally {
          lock.writeLock().unlock();
        }
      }
    }
    return Result.ofCount(0);
  }

  /** Whether the calling thread has a transaction open that it began with {@code BEGIN}. */
  public boolean hasOpenTransaction() {
    return explicitTransaction && lock.isWriteLockedByCurrentThread();
  }

  private void requireOwnTransaction() {
    if (!explicitTransaction || !lock.isWriteLockedByCurrentThread()) {
      throw new SqlExecutionException("no transaction is open in this session");
    }
  }

  private void requireOpen() {
    if (closed) {
      throw new SqlExecutionException("the database is closed");
    }
  }

  /** Discards the open transaction and the in-memory schema state that may depend on it. */
  private void abort() {
    pool.rollback();
    catalog.reload();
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
          throw new IllegalStateException("transaction statements are handled before binding");
      case BoundStatement.Explain s -> explain(s.statement(), params);
      case BoundStatement.Analyze s -> analyze(s);
    };
  }

  private Result select(BoundStatement.Select select, Object[] params) {
    Planner.Plan plan = new Planner(catalog, params).plan(select);
    Operator root = plan.root().build(new PlanNode.Env(params, options.sortMemoryBytes(), tempDir));
    List<Object[]> rows = new ArrayList<>();
    root.open();
    try {
      Object[] row;
      while ((row = root.next()) != null) {
        rows.add(row.length == plan.width() ? row : Arrays.copyOf(row, plan.width()));
      }
    } finally {
      root.close();
    }
    List<SqlType> types = select.outputs().stream().map(o -> o.expr().type()).toList();
    return Result.ofRows(plan.names(), types, rows);
  }

  private Result analyze(BoundStatement.Analyze analyze) {
    List<TableInfo> targets =
        analyze.table() == null
            ? catalog.allTables()
            : List.of(catalog.tableInfo(analyze.table().name()));
    for (TableInfo table : targets) {
      catalog.analyze(table);
    }
    return Result.ofCount(targets.size());
  }

  /** The plan of a statement as one text line per row, with estimated rows and cost. */
  private Result explain(BoundStatement statement, Object[] params) {
    List<String> lines =
        switch (statement) {
          case BoundStatement.Select s -> new Planner(catalog, params).plan(s).root().describe();
          case BoundStatement.Update s ->
              modification("Update", s.table().name(), s.where(), params);
          case BoundStatement.Delete s ->
              modification("Delete", s.table().name(), s.where(), params);
          case BoundStatement.Insert s ->
              List.of("Insert into " + s.table().name() + " (" + s.rows().size() + " rows)");
          default -> List.of(statement.getClass().getSimpleName());
        };
    List<Object[]> rows = lines.stream().map(line -> new Object[] {line}).toList();
    return Result.ofRows(List.of("plan"), List.of(SqlType.TEXT), rows);
  }

  private List<String> modification(String verb, String table, BoundExpr where, Object[] params) {
    Access access = Planner.accessFor(catalog.tableInfo(table), where, params);
    String filter = where == null ? "" : " filter " + Exprs.text(where, List.of(table));
    return List.of(
        verb + " " + table,
        String.format(
            Locale.ROOT,
            "  %s%s  (rows=%.0f cost=%.1f)",
            access.describe(List.of(table)),
            filter,
            access.matched,
            access.cost));
  }
}
