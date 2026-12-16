package dev.tinybase.it;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tinybase.sql.exec.Engine;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Benchmark for the planner: the same lookups run once through an index and once as a full scan
 * (the column is wrapped in an expression, which no index can serve). The plans are checked with
 * EXPLAIN, and the index must be at least 10 times faster; in practice it is 25 to 50 times faster.
 */
class IndexSpeedupTest {

  private static final int ROWS = 20_000;
  private static final int LOOKUPS = 300;

  @TempDir Path dir;

  @Test
  void indexedLookupsAreMuchFasterThanScans() {
    try (Engine engine = Engine.open(dir.resolve("speed.tbdb"))) {
      engine.execute("CREATE TABLE item (id INT PRIMARY KEY, code INT, name TEXT)");
      engine.execute("CREATE INDEX item_code ON item (code)");
      for (int batch = 0; batch < ROWS; batch += 2000) {
        engine.execute("BEGIN");
        for (int id = batch; id < batch + 2000; id++) {
          engine.execute("INSERT INTO item VALUES (?, ?, ?)", id, id * 7 % ROWS, "item" + id);
        }
        engine.execute("COMMIT");
      }
      engine.execute("ANALYZE");

      Random random = new Random(1);
      int[] keys = random.ints(LOOKUPS, 0, ROWS).toArray();
      for (String warm : new String[] {"id = ?", "id + 0 = ?", "code = ?", "code + 0 = ?"}) {
        time(engine, "SELECT name FROM item WHERE " + warm, keys);
      }
      long pointIndexed = time(engine, "SELECT name FROM item WHERE id = ?", keys);
      long pointScan = time(engine, "SELECT name FROM item WHERE id + 0 = ?", keys);
      long codeIndexed = time(engine, "SELECT name FROM item WHERE code = ?", keys);
      long codeScan = time(engine, "SELECT name FROM item WHERE code + 0 = ?", keys);

      assertThat(plan(engine, "SELECT name FROM item WHERE id = ?")).contains("IndexScan");
      assertThat(plan(engine, "SELECT name FROM item WHERE id + 0 = ?")).contains("SeqScan");
      assertThat(plan(engine, "SELECT name FROM item WHERE code = ?")).contains("item_code");
      System.out.printf(
          "index speed-up on %d rows, %d lookups: primary key %d ms vs scan %d ms (%.0fx),"
              + " secondary index %d ms vs scan %d ms (%.0fx)%n",
          ROWS,
          LOOKUPS,
          pointIndexed,
          pointScan,
          (double) pointScan / Math.max(1, pointIndexed),
          codeIndexed,
          codeScan,
          (double) codeScan / Math.max(1, codeIndexed));
      assertThat(pointScan).isGreaterThan(10 * Math.max(1, pointIndexed));
      assertThat(codeScan).isGreaterThan(10 * Math.max(1, codeIndexed));
    }
  }

  private static long time(Engine engine, String sql, int[] keys) {
    long start = System.nanoTime();
    for (int key : keys) {
      assertThat(engine.execute(sql, key).rows()).isNotEmpty();
    }
    return (System.nanoTime() - start) / 1_000_000;
  }

  private static String plan(Engine engine, String sql) {
    return (String) engine.execute("EXPLAIN " + sql, 1).rows().get(1)[0];
  }
}
