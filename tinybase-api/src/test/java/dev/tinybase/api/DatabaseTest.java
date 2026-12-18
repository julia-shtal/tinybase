package dev.tinybase.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.exec.Engine;
import dev.tinybase.sql.exec.Result;
import dev.tinybase.sql.exec.SqlExecutionException;
import dev.tinybase.sql.parser.Parser;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DatabaseTest {

  @TempDir Path dir;

  private Database open() {
    return Database.open(dir.resolve("test.tbdb"));
  }

  @Test
  void preparedStatementRunsManyTimesWithDifferentParameters() {
    try (Database db = open()) {
      db.execute("CREATE TABLE item (id INT PRIMARY KEY, name TEXT)");
      PreparedStatement insert = db.prepare("INSERT INTO item VALUES (?, ?)");
      for (long i = 0; i < 100; i++) {
        assertThat(insert.execute(i, "n" + i).affected()).isEqualTo(1);
      }
      PreparedStatement find = db.prepare("SELECT name FROM item WHERE id = ?");
      assertThat(find.execute(42L).rows()).hasSize(1);
      assertThat(find.execute(42L).rows().get(0)[0]).isEqualTo("n42");
      assertThat(find.execute(1000L).rows()).isEmpty();
      assertThat(find.sql()).isEqualTo("SELECT name FROM item WHERE id = ?");
    }
  }

  @Test
  void preparedStatementSeesTablesCreatedAfterItWasPreparedAndFailsAfterTheyAreDropped() {
    try (Database db = open()) {
      PreparedStatement count = db.prepare("SELECT COUNT(*) FROM t");
      assertThatThrownBy(count::execute).isInstanceOf(RuntimeException.class);
      db.execute("CREATE TABLE t (a INT)");
      db.execute("INSERT INTO t VALUES (1), (2)");
      assertThat(count.execute().rows().get(0)[0]).isEqualTo(2L);
      db.execute("DROP TABLE t");
      assertThatThrownBy(count::execute).isInstanceOf(RuntimeException.class);
    }
  }

  @Test
  void prepareRejectsBadSqlImmediately() {
    try (Database db = open()) {
      assertThatThrownBy(() -> db.prepare("SELEC 1")).isInstanceOf(SqlSyntaxException.class);
    }
  }

  @Test
  void transactionCommitsWhenWorkReturnsAndReturnsItsValue() {
    try (Database db = open()) {
      db.execute("CREATE TABLE t (a INT)");
      long count =
          db.inTransaction(
              () -> {
                db.execute("INSERT INTO t VALUES (1), (2)");
                return (Long) db.execute("SELECT COUNT(*) FROM t").rows().get(0)[0];
              });
      assertThat(count).isEqualTo(2);
      assertThat(db.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]).isEqualTo(2L);
    }
  }

  @Test
  void transactionRollsBackWhenWorkThrows() {
    try (Database db = open()) {
      db.execute("CREATE TABLE t (a INT)");
      assertThatThrownBy(
              () ->
                  db.inTransaction(
                      () -> {
                        db.execute("INSERT INTO t VALUES (1)");
                        throw new IllegalStateException("boom");
                      }))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("boom");
      assertThat(db.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]).isEqualTo(0L);
      db.inTransaction(() -> db.execute("INSERT INTO t VALUES (7)"));
      assertThat(db.execute("SELECT a FROM t").rows().get(0)[0]).isEqualTo(7L);
    }
  }

  @Test
  void transactionThatTheEngineRolledBackReportsTheOriginalFailure() {
    Engine.Options small = new Engine.Options(16, 1 << 20);
    try (Database db = Database.open(dir.resolve("small.tbdb"), small)) {
      db.execute("CREATE TABLE t (a INT PRIMARY KEY, b TEXT)");
      String big = "x".repeat(3000);
      assertThatThrownBy(
              () ->
                  db.inTransaction(
                      () -> {
                        for (long i = 0; i < 200; i++) {
                          db.execute("INSERT INTO t VALUES (?, ?)", i, big);
                        }
                      }))
          .isInstanceOf(SqlExecutionException.class)
          .hasMessageContaining("transaction rolled back")
          .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1));
      assertThat(db.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]).isEqualTo(0L);
    }
  }

  @Test
  void commitFailureLeavesNothingBehind() {
    try (Database db = open()) {
      db.execute("CREATE TABLE t (a INT PRIMARY KEY)");
      assertThatThrownBy(
              () ->
                  db.inTransaction(
                      () -> {
                        db.execute("INSERT INTO t VALUES (1)");
                        db.execute("INSERT INTO t VALUES (1)");
                      }))
          .isInstanceOf(RuntimeException.class);
      assertThat(db.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]).isEqualTo(0L);
    }
  }

  @Test
  void dataSurvivesCloseAndReopen() {
    try (Database db = open()) {
      db.executeScript(
          "CREATE TABLE t (a INT PRIMARY KEY, b TEXT); INSERT INTO t VALUES (1, 'x');");
      db.checkpoint();
    }
    try (Database db = open()) {
      assertThat(db.execute("SELECT b FROM t WHERE a = 1").rows().get(0)[0]).isEqualTo("x");
    }
  }

  @Test
  void describesTablesAndIndexes() {
    try (Database db = open()) {
      db.execute("CREATE TABLE t (a INT PRIMARY KEY, b TEXT UNIQUE, c DOUBLE)");
      db.execute("CREATE INDEX t_c ON t (c)");
      assertThat(db.tables()).extracting("name").containsExactly("t");
      assertThat(db.indexes()).extracting("name").containsExactly("t_c");
    }
  }

  @Test
  void usingAClosedDatabaseFails() {
    Database db = open();
    db.close();
    db.close();
    assertThatThrownBy(() -> db.execute("SELECT 1")).isInstanceOf(SqlExecutionException.class);
    assertThatThrownBy(db::tables).isInstanceOf(SqlExecutionException.class);
  }

  @Test
  void reportsWhetherTheCallingThreadHasATransactionOpen() throws Exception {
    try (Database db = open();
        ExecutorService other = Executors.newSingleThreadExecutor()) {
      db.execute("CREATE TABLE t (a INT)");
      assertThat(db.hasOpenTransaction()).isFalse();
      db.execute("BEGIN");
      assertThat(db.hasOpenTransaction()).isTrue();
      assertThat(other.submit(db::hasOpenTransaction).get()).isFalse();
      db.execute("ROLLBACK");
      assertThat(db.hasOpenTransaction()).isFalse();
    }
  }

  @Test
  void resultsNameTheTypeOfEveryColumn() {
    try (Database db = open()) {
      db.execute("CREATE TABLE t (i INT, d DOUBLE, s TEXT, b BOOL)");
      Result r = db.execute("SELECT i, d, s, b, i + 1, COUNT(*) FROM t GROUP BY i, d, s, b");
      assertThat(r.types())
          .containsExactly(
              SqlType.INT, SqlType.DOUBLE, SqlType.TEXT, SqlType.BOOL, SqlType.INT, SqlType.INT);
      assertThat(db.execute("EXPLAIN SELECT * FROM t").types()).containsExactly(SqlType.TEXT);
      assertThat(db.execute("INSERT INTO t VALUES (1, 1.0, 'a', TRUE)").types()).isEmpty();
    }
  }

  @Test
  void parsedStatementsCanBeRunAndDescribedWithoutRunningThem() {
    try (Database db = open()) {
      db.execute("CREATE TABLE t (id INT PRIMARY KEY, name TEXT)");
      Statement insert = Parser.parse("INSERT INTO t VALUES (?, ?)");
      assertThat(db.describe(insert).columns()).isEmpty();
      assertThat(db.execute(insert, 1L, "a").affected()).isEqualTo(1);

      Statement select = Parser.parse("SELECT name AS label, id + 1 FROM t");
      Result described = db.describe(select);
      assertThat(described.columns()).hasSize(2).first().isEqualTo("label");
      assertThat(described.types()).containsExactly(SqlType.TEXT, SqlType.INT);
      assertThat(described.rows()).isEmpty();
      assertThat(described.columns()).isEqualTo(db.execute(select).columns());

      assertThat(db.describe(Parser.parse("EXPLAIN SELECT * FROM t")).columns())
          .containsExactly("plan");
      assertThatThrownBy(() -> db.describe(Parser.parse("SELECT * FROM missing")))
          .isInstanceOf(RuntimeException.class);
      assertThat(db.execute("SELECT COUNT(*) FROM t").rows().get(0)[0]).isEqualTo(1L);
    }
  }

  @Test
  void threadsShareADatabase() throws Exception {
    try (Database db = open();
        ExecutorService pool = Executors.newFixedThreadPool(4)) {
      db.execute("CREATE TABLE t (id INT PRIMARY KEY, who INT)");
      PreparedStatement insert = db.prepare("INSERT INTO t VALUES (?, ?)");
      List<Future<?>> done = new ArrayList<>();
      for (int w = 0; w < 4; w++) {
        long who = w;
        done.add(
            pool.submit(
                () -> {
                  for (long i = 0; i < 50; i++) {
                    insert.execute(who * 1000 + i, who);
                  }
                }));
      }
      for (Future<?> f : done) {
        f.get();
      }
      Result r = db.execute("SELECT COUNT(*) FROM t");
      assertThat(r.rows().get(0)[0]).isEqualTo(200L);
    }
  }
}
