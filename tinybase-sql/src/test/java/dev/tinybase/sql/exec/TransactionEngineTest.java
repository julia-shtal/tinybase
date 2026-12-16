package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransactionEngineTest {

  @TempDir Path dir;

  private Path file;
  private Engine engine;

  @BeforeEach
  void open() {
    file = dir.resolve("tx.tbdb");
    engine = Engine.open(file, new Engine.Options(64, 1 << 20, false, 1 << 20));
  }

  @AfterEach
  void close() {
    engine.close();
  }

  private long count(String table) {
    return (Long) engine.execute("SELECT COUNT(*) FROM " + table).rows().get(0)[0];
  }

  @Test
  void commitMakesChangesPermanentAndRollbackDiscardsThem() {
    engine.execute("CREATE TABLE t (id INT PRIMARY KEY, v TEXT)");
    engine.execute("INSERT INTO t VALUES (1, 'a')");

    engine.execute("BEGIN");
    engine.execute("INSERT INTO t VALUES (2, 'b')");
    engine.execute("UPDATE t SET v = 'z' WHERE id = 1");
    assertThat(count("t")).isEqualTo(2);
    engine.execute("ROLLBACK");

    assertThat(count("t")).isEqualTo(1);
    assertThat(engine.execute("SELECT v FROM t").rows().get(0)[0]).isEqualTo("a");

    engine.execute("BEGIN");
    engine.execute("INSERT INTO t VALUES (3, 'c')");
    engine.execute("COMMIT");
    assertThat(count("t")).isEqualTo(2);
    engine.verifyIntegrity();
  }

  @Test
  void schemaChangesAreTransactional() {
    engine.execute("CREATE TABLE keep (a INT)");
    engine.execute("INSERT INTO keep VALUES (1)");

    engine.execute("BEGIN");
    engine.execute("CREATE TABLE temp (a INT)");
    engine.execute("CREATE INDEX keep_a ON keep (a)");
    engine.execute("DROP TABLE keep");
    engine.execute("ROLLBACK");

    assertThat(count("keep")).isEqualTo(1);
    assertThatThrownBy(() -> engine.execute("SELECT * FROM temp")).isNotNull();
    engine.execute("CREATE TABLE temp (a INT)");
    engine.execute("CREATE INDEX keep_a ON keep (a)");
    engine.verifyIntegrity();
  }

  @Test
  void aFailingStatementDoesNotEndTheTransaction() {
    engine.execute("CREATE TABLE t (id INT PRIMARY KEY)");

    engine.execute("BEGIN");
    engine.execute("INSERT INTO t VALUES (1)");
    assertThatThrownBy(() -> engine.execute("INSERT INTO t VALUES (2), (1)"))
        .isInstanceOf(ConstraintViolationException.class);
    engine.execute("INSERT INTO t VALUES (3)");
    engine.execute("COMMIT");

    assertThat(count("t")).isEqualTo(2);
  }

  @Test
  void aFailingAutocommitStatementLeavesNothingBehind() {
    engine.executeScript("CREATE TABLE t (a INT); INSERT INTO t VALUES (1), (1);");

    assertThatThrownBy(() -> engine.execute("CREATE UNIQUE INDEX t_a ON t (a)"))
        .isInstanceOf(ConstraintViolationException.class);

    assertThat(engine.execute("CREATE INDEX t_a ON t (a)").affected()).isZero();
    engine.verifyIntegrity();
  }

  @Test
  void transactionStatementsAreChecked() {
    assertThatThrownBy(() -> engine.execute("COMMIT"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("no transaction");
    assertThatThrownBy(() -> engine.execute("ROLLBACK")).isInstanceOf(SqlExecutionException.class);
    engine.execute("BEGIN");
    assertThatThrownBy(() -> engine.execute("BEGIN"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("already open");
    assertThatThrownBy(() -> engine.checkpoint()).isInstanceOf(SqlExecutionException.class);
    engine.execute("COMMIT");
  }

  @Test
  void aTransactionTooBigForThePoolIsRolledBack() {
    engine.close();
    engine =
        Engine.open(dir.resolve("small.tbdb"), new Engine.Options(24, 1 << 20, false, 1 << 20));
    engine.execute("CREATE TABLE t (id INT PRIMARY KEY, s TEXT)");
    String filler = "x".repeat(300);
    engine.execute("BEGIN");

    assertThatThrownBy(
            () -> {
              for (int i = 0; i < 1000; i++) {
                engine.execute("INSERT INTO t VALUES (?, ?)", i, filler);
              }
            })
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("transaction rolled back");

    assertThat(count("t")).isZero();
    engine.execute("INSERT INTO t VALUES (1, 'works again')");
    assertThat(count("t")).isEqualTo(1);
    engine.verifyIntegrity();
  }

  @Test
  void closingRollsBackAnOpenTransactionAndCommittedDataSurvives() {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("INSERT INTO t VALUES (1)");
    engine.execute("BEGIN");
    engine.execute("INSERT INTO t VALUES (2)");
    engine.close();

    engine = Engine.open(file);

    assertThat(count("t")).isEqualTo(1);
  }

  @Test
  void usingAClosedEngineFails() {
    engine.close();

    assertThatThrownBy(() -> engine.execute("SELECT 1"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("closed");
    engine = Engine.open(file);
  }

  @Test
  void otherThreadsWaitForTheWriterAndNeverSeeUncommittedRows() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      engine.execute("BEGIN");
      engine.execute("INSERT INTO t VALUES (1), (2), (3)");
      CountDownLatch started = new CountDownLatch(1);
      Future<Long> reader =
          executor.submit(
              () -> {
                started.countDown();
                return count("t");
              });
      started.await();
      Thread.sleep(150);
      assertThat(reader.isDone()).isFalse();

      engine.execute("COMMIT");

      assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo(3L);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void readersSeeOnlyCommittedTransfersWhileAWriterRuns() throws Exception {
    engine.execute("CREATE TABLE account (id INT PRIMARY KEY, balance INT)");
    engine.execute("INSERT INTO account VALUES (1, 500), (2, 500)");
    AtomicBoolean done = new AtomicBoolean();
    ExecutorService executor = Executors.newFixedThreadPool(4);
    List<Future<Integer>> readers = new ArrayList<>();
    try {
      for (int r = 0; r < 3; r++) {
        readers.add(
            executor.submit(
                () -> {
                  int checks = 0;
                  while (!done.get()) {
                    Object total =
                        engine.execute("SELECT SUM(balance) FROM account").rows().get(0)[0];
                    assertThat(total).isEqualTo(1000L);
                    checks++;
                  }
                  return checks;
                }));
      }
      Future<?> writer =
          executor.submit(
              () -> {
                for (int i = 0; i < 300; i++) {
                  engine.execute("BEGIN");
                  engine.execute("UPDATE account SET balance = balance - 7 WHERE id = 1");
                  engine.execute("UPDATE account SET balance = balance + 7 WHERE id = 2");
                  engine.execute(i % 5 == 0 ? "ROLLBACK" : "COMMIT");
                }
              });
      writer.get(60, TimeUnit.SECONDS);
      done.set(true);
      for (Future<Integer> reader : readers) {
        assertThat(reader.get(10, TimeUnit.SECONDS)).isPositive();
      }
    } finally {
      executor.shutdownNow();
    }

    assertThat(engine.execute("SELECT balance FROM account WHERE id = 2").rows().get(0)[0])
        .isEqualTo(500L + 7 * 240);
  }

  @Test
  void checkpointsKeepTheLogSmall() {
    engine.close();
    engine = Engine.open(dir.resolve("ck.tbdb"), new Engine.Options(64, 1 << 20, false, 30_000));
    engine.execute("CREATE TABLE t (id INT PRIMARY KEY, s TEXT)");

    for (int i = 0; i < 300; i++) {
      engine.execute("INSERT INTO t VALUES (?, 'row')", i);
    }

    assertThat(dir.resolve("ck.tbdb-wal").toFile().length()).isLessThan(60_000);
    assertThat(count("t")).isEqualTo(300);
  }
}
