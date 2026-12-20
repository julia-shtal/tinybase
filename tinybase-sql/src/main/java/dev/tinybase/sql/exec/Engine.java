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
import dev.tinybase.storage.Snapshot;
import dev.tinybase.storage.StorageException;
import dev.tinybase.storage.Wal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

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
 * <p>Concurrency: many threads may share an engine. A query runs on a snapshot of the database
 * taken when it starts: it takes no lock, never waits for a writer and never sees uncommitted data
 * or a commit that happens while it runs. Writes and transactions are exclusive: they take the
 * writer lock, and a transaction holds it from {@code BEGIN} to {@code COMMIT}, so there is one
 * writer at a time. The thread with a transaction open reads the live state, so it sees its own
 * changes. Transaction statements belong to the thread that issued {@code BEGIN}.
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

  /** The writer lock; queries do not take it. */
  private final ReentrantLock lock = new ReentrantLock();

  /** Whether a transaction opened by BEGIN is running; guarded by {@code lock}. */
  private boolean explicitTransaction;

  /**
   * The read-only transaction of the calling thread, if it has one: a snapshot taken by {@code
   * BEGIN READ ONLY} and the catalog view on it. It holds no lock and no frame, only the old page
   * versions that the snapshot needs.
   */
  private final ThreadLocal<ReadTransaction> readTransaction = new ThreadLocal<>();

  private record ReadTransaction(Snapshot snapshot, PersistentCatalog view) {}

  /** Set under {@code lock}; read without it by queries. */
  private volatile boolean closed;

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
    lock.lock();
    try {
      if (explicitTransaction) {
        throw new SqlExecutionException("cannot checkpoint inside a transaction");
      }
      pool.checkpoint();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Rolls back an open transaction, checkpoints and closes the files. If another thread has a
   * transaction open, this waits until it ends. Queries must not run while the engine closes.
   */
  @Override
  public void close() {
    endReadTransaction();
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      if (explicitTransaction) {
        // Only the thread that issued BEGIN can get here with a transaction open (any other thread
        // waits above until it ends), so it holds the lock twice: release the hold of BEGIN.
        explicitTransaction = false;
        try {
          abort();
        } finally {
          lock.unlock();
        }
      }
      try {
        pool.checkpoint();
      } finally {
        wal.close();
        pager.close();
      }
    } finally {
      lock.unlock();
    }
  }

  /** The definitions of all tables, in creation order. */
  public List<TableSchema> tables() {
    return read(view -> view.allTables().stream().map(t -> t.schema).toList());
  }

  /** The definitions of the indexes made with CREATE INDEX; UNIQUE constraints are in the table. */
  public List<IndexSchema> indexes() {
    return read(PersistentCatalog::allIndexes);
  }

  /** Checks that every tree is well formed and every index matches its table; for tests. */
  public void verifyIntegrity() {
    lock.lock();
    try {
      IntegrityCheck.run(catalog);
    } finally {
      lock.unlock();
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
    return read(
        view ->
            switch (statement) {
              case Statement.Select s -> {
                BoundStatement.Select bound = (BoundStatement.Select) new Binder(view).bind(s);
                yield Result.ofRows(
                    bound.outputs().stream().map(BoundStatement.Output::name).toList(),
                    bound.outputs().stream().map(o -> o.expr().type()).toList(),
                    List.of());
              }
              case Statement.Explain e -> {
                new Binder(view).bind(e);
                yield Result.ofRows(List.of("plan"), List.of(SqlType.TEXT), List.of());
              }
              default -> Result.ofCount(0);
            });
  }

  /**
   * Runs {@code work} against the catalog as of now and holds no lock while it runs. The thread
   * that has a transaction open reads the live catalog instead, so it sees its own changes. The
   * view and its trees must not escape {@code work}: the snapshot is closed when it returns.
   */
  private <T> T read(Function<PersistentCatalog, T> work) {
    requireOpen();
    ReadTransaction readOnly = readTransaction.get();
    if (readOnly != null) {
      return work.apply(readOnly.view());
    }
    if (hasOpenTransaction()) {
      return work.apply(catalog);
    }
    // Opened without the writer lock on purpose: a query must not wait for an open transaction.
    // The pool's monitor, which every writer call takes, makes the snapshot a whole commit.
    try (Snapshot snapshot = pool.openSnapshot()) {
      return work.apply(catalog.viewAt(snapshot));
    }
  }

  private Result query(Statement statement, Object[] params) {
    // run() collects every row before it returns, so nothing reads the snapshot after it closes.
    return read(view -> run(new Binder(view).bind(statement), params, view));
  }

  /** Runs a statement that may write, in its own transaction unless one is open. */
  private Result change(Statement statement, Object[] params) {
    if (readTransaction.get() != null) {
      throw new SqlExecutionException("cannot change data in a read-only transaction");
    }
    lock.lock();
    try {
      requireOpen();
      BoundStatement bound = new Binder(catalog).bind(statement);
      if (explicitTransaction) {
        return inTransaction(bound, params);
      }
      pool.begin();
      try {
        Result result = run(bound, params, catalog);
        pool.commit();
        return result;
      } catch (RuntimeException | Error e) {
        abort();
        throw e;
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Runs a statement inside the open transaction. The caller holds the lock twice (once for BEGIN,
   * once for the statement); a storage failure ends the transaction and releases the hold of BEGIN.
   */
  private Result inTransaction(BoundStatement bound, Object[] params) {
    try {
      return run(bound, params, catalog);
    } catch (StorageException e) {
      try {
        abort();
      } finally {
        explicitTransaction = false;
        lock.unlock();
      }
      throw new SqlExecutionException("transaction rolled back: " + e.getMessage(), e);
    }
  }

  private Result transaction(Statement.Transaction statement) {
    switch (statement.action()) {
      case BEGIN_READ_ONLY -> {
        requireOpen();
        if (hasOpenTransaction()) {
          throw new SqlExecutionException("a transaction is already open");
        }
        // No writer lock: the snapshot is the whole transaction. The pool's monitor makes it a
        // whole commit (see read()).
        Snapshot snapshot = pool.openSnapshot();
        try {
          readTransaction.set(new ReadTransaction(snapshot, catalog.viewAt(snapshot)));
        } catch (RuntimeException | Error e) {
          snapshot.close();
          throw e;
        }
      }
      case BEGIN -> {
        if (readTransaction.get() != null) {
          throw new SqlExecutionException("a transaction is already open");
        }
        // The lock stays held until COMMIT or ROLLBACK; it is released here only if BEGIN fails.
        boolean begun = false;
        lock.lock();
        try {
          requireOpen();
          if (explicitTransaction) {
            throw new SqlExecutionException("a transaction is already open");
          }
          pool.begin();
          explicitTransaction = true;
          begun = true;
        } finally {
          if (!begun) {
            lock.unlock();
          }
        }
      }
      case COMMIT -> {
        if (endReadTransaction()) {
          return Result.ofCount(0);
        }
        requireOwnTransaction();
        explicitTransaction = false;
        try {
          pool.commit();
        } catch (RuntimeException | Error e) {
          abort();
          throw e;
        } finally {
          lock.unlock();
        }
      }
      case ROLLBACK -> {
        if (endReadTransaction()) {
          return Result.ofCount(0);
        }
        requireOwnTransaction();
        explicitTransaction = false;
        try {
          abort();
        } finally {
          lock.unlock();
        }
      }
    }
    return Result.ofCount(0);
  }

  /** Closes the read-only transaction of the calling thread; false if it has none. */
  private boolean endReadTransaction() {
    ReadTransaction readOnly = readTransaction.get();
    if (readOnly == null) {
      return false;
    }
    readTransaction.remove();
    readOnly.snapshot().close();
    return true;
  }

  /**
   * Whether the calling thread has a transaction open that it began with {@code BEGIN} or {@code
   * BEGIN READ ONLY}.
   */
  public boolean hasOpenTransaction() {
    if (readTransaction.get() != null) {
      return true;
    }
    // The lock check comes first: explicitTransaction may only be read by the thread holding it.
    return lock.isHeldByCurrentThread() && explicitTransaction;
  }

  private void requireOwnTransaction() {
    if (!hasOpenTransaction()) {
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

  /**
   * Runs a bound statement against {@code cat}: the live catalog for writes and for the reads of
   * the thread with a transaction open, else a snapshot view.
   */
  private Result run(BoundStatement bound, Object[] params, PersistentCatalog cat) {
    return switch (bound) {
      case BoundStatement.Select s -> select(s, params, cat);
      case BoundStatement.Insert s -> Result.ofCount(new Dml(cat, params).insert(s));
      case BoundStatement.Update s -> Result.ofCount(new Dml(cat, params).update(s));
      case BoundStatement.Delete s -> Result.ofCount(new Dml(cat, params).delete(s));
      case BoundStatement.CreateTable s -> {
        if (cat.table(s.schema().name()).isEmpty()) {
          cat.createTable(s.schema());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.CreateIndex s -> {
        if (cat.index(s.index().name()).isEmpty()) {
          cat.createIndex(s.index());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.DropTable s -> {
        if (s.schema() != null) {
          cat.dropTable(s.name());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.DropIndex s -> {
        if (s.index() != null) {
          if (cat.indexInfo(s.name()).isConstraint()) {
            throw new SqlExecutionException(
                "index '" + s.name() + "' belongs to a UNIQUE constraint and cannot be dropped");
          }
          cat.dropIndex(s.name());
        }
        yield Result.ofCount(0);
      }
      case BoundStatement.Transaction s ->
          throw new IllegalStateException("transaction statements are handled before binding");
      case BoundStatement.Explain s -> explain(s.statement(), params, cat);
      case BoundStatement.Analyze s -> analyze(s, cat);
    };
  }

  private Result select(BoundStatement.Select select, Object[] params, PersistentCatalog cat) {
    Planner.Plan plan = new Planner(cat, params).plan(select);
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

  private Result analyze(BoundStatement.Analyze analyze, PersistentCatalog cat) {
    List<TableInfo> targets =
        analyze.table() == null ? cat.allTables() : List.of(cat.tableInfo(analyze.table().name()));
    for (TableInfo table : targets) {
      cat.analyze(table);
    }
    return Result.ofCount(targets.size());
  }

  /** The plan of a statement as one text line per row, with estimated rows and cost. */
  private Result explain(BoundStatement statement, Object[] params, PersistentCatalog cat) {
    List<String> lines =
        switch (statement) {
          case BoundStatement.Select s -> new Planner(cat, params).plan(s).root().describe();
          case BoundStatement.Update s ->
              modification("Update", s.table().name(), s.where(), params, cat);
          case BoundStatement.Delete s ->
              modification("Delete", s.table().name(), s.where(), params, cat);
          case BoundStatement.Insert s ->
              List.of("Insert into " + s.table().name() + " (" + s.rows().size() + " rows)");
          default -> List.of(statement.getClass().getSimpleName());
        };
    List<Object[]> rows = lines.stream().map(line -> new Object[] {line}).toList();
    return Result.ofRows(List.of("plan"), List.of(SqlType.TEXT), rows);
  }

  private List<String> modification(
      String verb, String table, BoundExpr where, Object[] params, PersistentCatalog cat) {
    Access access = Planner.accessFor(cat.tableInfo(table), where, params);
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
