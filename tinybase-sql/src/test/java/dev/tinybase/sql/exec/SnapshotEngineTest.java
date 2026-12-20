package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.catalog.TableSchema;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Queries run on a snapshot: they never wait for the writer and never see uncommitted data. */
class SnapshotEngineTest {

  @TempDir Path dir;

  private Engine engine;
  private ExecutorService executor;

  @BeforeEach
  void open() {
    engine = Engine.open(dir.resolve("snap.tbdb"), new Engine.Options(64, 1 << 20, false, 1 << 20));
    executor = Executors.newFixedThreadPool(5);
  }

  @AfterEach
  void close() {
    executor.shutdownNow();
    engine.close();
  }

  private long count(String table) {
    return (Long) engine.execute("SELECT COUNT(*) FROM " + table).rows().get(0)[0];
  }

  @Test
  void readersDoNotWaitForAnOpenTransaction() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("INSERT INTO t VALUES (1)");
    engine.execute("BEGIN");
    engine.execute("INSERT INTO t VALUES (2), (3)");

    Future<Long> reader = executor.submit(() -> count("t"));

    assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
    assertThat(count("t")).isEqualTo(3L);
    engine.execute("ROLLBACK");
  }

  @Test
  void countsSeenByAReaderOnlyGrowAndAreWholeCommits() throws Exception {
    engine.execute("CREATE TABLE t (a INT PRIMARY KEY)");
    AtomicBoolean done = new AtomicBoolean();
    Future<Long> reader =
        executor.submit(
            () -> {
              long last = 0;
              while (!done.get()) {
                long now = count("t");
                assertThat(now % 10).isZero();
                assertThat(now).isGreaterThanOrEqualTo(last);
                last = now;
              }
              return last;
            });
    for (int i = 0; i < 200; i++) {
      engine.execute("BEGIN");
      for (int j = 0; j < 10; j++) {
        engine.execute("INSERT INTO t VALUES (?)", i * 10 + j);
      }
      engine.execute("COMMIT");
    }
    done.set(true);
    assertThat(reader.get(10, TimeUnit.SECONDS)).isLessThanOrEqualTo(2000L);
    assertThat(count("t")).isEqualTo(2000L);
  }

  @Test
  void readerKeepsWorkingWhileATransactionDropsAndCreatesTables() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("INSERT INTO t VALUES (1), (2)");
    engine.execute("BEGIN");
    engine.execute("DROP TABLE t");
    engine.execute("CREATE TABLE t (a INT, b INT)");

    Future<Long> reader = executor.submit(() -> count("t"));

    assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo(2L);
    engine.execute("COMMIT");
    assertThat(count("t")).isZero();
  }

  @Test
  void otherThreadsSeeSchemaChangesOnlyOnceTheyAreCommitted() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("INSERT INTO t VALUES (1)");
    // Fill the catalog cache with the committed state first.
    assertThat(executor.submit(() -> width("t")).get(5, TimeUnit.SECONDS)).isEqualTo(1);
    engine.execute("BEGIN");
    engine.execute("DROP TABLE t");
    engine.execute("CREATE TABLE t (a INT, b INT, c INT)");
    engine.execute("CREATE TABLE u (a INT)");

    assertThat(executor.submit(() -> width("t")).get(5, TimeUnit.SECONDS)).isEqualTo(1);
    assertThat(executor.submit(() -> tableNames()).get(5, TimeUnit.SECONDS)).containsExactly("t");
    assertThat(width("t")).isEqualTo(3);
    engine.execute("COMMIT");

    assertThat(executor.submit(() -> width("t")).get(5, TimeUnit.SECONDS)).isEqualTo(3);
    assertThat(executor.submit(() -> tableNames()).get(5, TimeUnit.SECONDS))
        .containsExactly("t", "u");
  }

  private int width(String table) {
    return engine.execute("SELECT * FROM " + table).columns().size();
  }

  private List<String> tableNames() {
    return engine.tables().stream().map(TableSchema::name).toList();
  }

  @Test
  void catalogQueriesOfOtherThreadsSeeOnlyCommittedTables() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("BEGIN");
    engine.execute("CREATE TABLE u (a INT)");
    engine.execute("CREATE INDEX t_a ON t (a)");

    Future<List<String>> tables =
        executor.submit(() -> engine.tables().stream().map(TableSchema::name).toList());
    Future<Integer> indexes = executor.submit(() -> engine.indexes().size());

    assertThat(tables.get(5, TimeUnit.SECONDS)).containsExactly("t");
    assertThat(indexes.get(5, TimeUnit.SECONDS)).isZero();
    assertThat(engine.tables()).hasSize(2);
    engine.execute("COMMIT");
    assertThat(executor.submit(() -> engine.tables().size()).get(5, TimeUnit.SECONDS)).isEqualTo(2);
  }

  @Test
  void accountsAlwaysAddUpWhileMoneyMoves() throws Exception {
    engine.execute("CREATE TABLE account (id INT PRIMARY KEY, balance INT)");
    engine.execute("INSERT INTO account VALUES (1, 500), (2, 500)");
    AtomicBoolean done = new AtomicBoolean();
    List<Future<Long>> readers = new ArrayList<>();
    for (int r = 0; r < 4; r++) {
      readers.add(
          executor.submit(
              () -> {
                long checks = 0;
                while (!done.get()) {
                  Result sum = engine.execute("SELECT SUM(balance) FROM account");
                  assertThat(sum.rows().get(0)[0]).isEqualTo(1000L);
                  checks++;
                }
                return checks;
              }));
    }
    for (int i = 0; i < 300; i++) {
      engine.execute("BEGIN");
      engine.execute("UPDATE account SET balance = balance - 7 WHERE id = 1");
      engine.execute("UPDATE account SET balance = balance + 7 WHERE id = 2");
      engine.execute("COMMIT");
    }
    done.set(true);
    for (Future<Long> reader : readers) {
      assertThat(reader.get(10, TimeUnit.SECONDS)).isPositive();
    }
  }

  @Test
  void aReadOnlyTransactionKeepsOneSnapshotAcrossStatements() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("INSERT INTO t VALUES (1)");

    engine.execute("BEGIN READ ONLY");
    assertThat(engine.hasOpenTransaction()).isTrue();
    assertThat(count("t")).isEqualTo(1L);

    // Another thread commits data and a new table; the transaction does not see either.
    executor
        .submit(
            () -> {
              engine.execute("INSERT INTO t VALUES (2)");
              engine.execute("CREATE TABLE u (b INT)");
            })
        .get(5, TimeUnit.SECONDS);
    assertThat(count("t")).isEqualTo(1L);
    assertThatThrownBy(() -> count("u")).isInstanceOf(RuntimeException.class);

    engine.execute("COMMIT");
    assertThat(engine.hasOpenTransaction()).isFalse();
    assertThat(count("t")).isEqualTo(2L);
  }

  @Test
  void aReadOnlyTransactionDoesNotBlockTheWriterAndRejectsWrites() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("BEGIN READ ONLY");

    assertThatThrownBy(() -> engine.execute("INSERT INTO t VALUES (1)"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("read-only");
    assertThatThrownBy(() -> engine.execute("CREATE TABLE x (a INT)"))
        .isInstanceOf(SqlExecutionException.class);
    assertThatThrownBy(() -> engine.execute("BEGIN")).isInstanceOf(SqlExecutionException.class);
    assertThatThrownBy(() -> engine.execute("BEGIN READ ONLY"))
        .isInstanceOf(SqlExecutionException.class);

    // The writer role is free: another thread can write and commit while this one is open.
    executor.submit(() -> engine.execute("INSERT INTO t VALUES (7)")).get(5, TimeUnit.SECONDS);
    assertThat(count("t")).isZero();
    engine.execute("ROLLBACK");
    assertThat(count("t")).isEqualTo(1L);
  }

  @Test
  void closingTheEngineEndsTheReadOnlyTransactionOfTheCaller() {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("BEGIN READ ONLY");
    engine.close();
    engine = Engine.open(dir.resolve("snap.tbdb"), new Engine.Options(64, 1 << 20, false, 1 << 20));
    assertThat(engine.hasOpenTransaction()).isFalse();
  }
}
