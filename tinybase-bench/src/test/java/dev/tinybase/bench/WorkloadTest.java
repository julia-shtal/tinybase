package dev.tinybase.bench;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkloadTest {

  private static final int ROWS = 3_000;

  @TempDir Path dir;

  private long[] answers(Db db) {
    Workload.load(db, ROWS);
    Workload.analyze(db);
    long count = db.prepare("SELECT COUNT(*) FROM item").run();
    long point = db.prepare(Workload.POINT).run(1234L);
    long range = db.prepare(Workload.RANGE).run(100L, 199L);
    long join = db.prepare(Workload.JOIN).run(500L, 1499L);
    return new long[] {count, point, range, join};
  }

  @Test
  void bothEnginesLoadTheSameDataAndAnswerTheBenchmarkQueriesAlike() {
    long[] tiny;
    long[] lite;
    try (Db db = Db.tinybase(dir.resolve("tiny.db"))) {
      tiny = answers(db);
    }
    try (Db db = Db.sqlite(dir.resolve("lite.db"))) {
      lite = answers(db);
    }
    assertThat(tiny).containsExactly(lite);
    assertThat(tiny[0]).isEqualTo(ROWS);
    assertThat(tiny[1]).isPositive();
    assertThat(tiny[3]).isPositive();
  }

  @Test
  void preparedStatementsReturnAffectedCountsForWrites() {
    try (Db db = Db.tinybase(dir.resolve("w.db"))) {
      db.execute("CREATE TABLE t (a INT)");
      assertThat(db.prepare("INSERT INTO t VALUES (?)").run(1L)).isEqualTo(1);
    }
    try (Db db = Db.sqlite(dir.resolve("w2.db"))) {
      db.execute("CREATE TABLE t (a INT)");
      assertThat(db.prepare("INSERT INTO t VALUES (?)").run(1L)).isEqualTo(1);
    }
  }
}
