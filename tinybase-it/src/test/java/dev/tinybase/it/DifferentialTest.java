package dev.tinybase.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import dev.tinybase.it.RandomSql.Table;
import dev.tinybase.sql.SqlException;
import dev.tinybase.sql.exec.Engine;
import dev.tinybase.sql.exec.Result;
import dev.tinybase.sql.exec.SqlExecutionException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Differential test: random schemas, data, queries and modifications are run on TinyBase and on
 * SQLite; results, affected row counts and the success or failure of every statement must agree.
 * Failures print the seed; rerun one iteration with {@code -Dtinybase.diff.seed=<seed>
 * -Dtinybase.diff.iterations=1}.
 */
class DifferentialTest {

  private static final long SEED = Long.getLong("tinybase.diff.seed", 20261216L);
  private static final int ITERATIONS = Integer.getInteger("tinybase.diff.iterations", 60);
  private static final int JDBC_ITERATIONS = Integer.getInteger("tinybase.diff.jdbc.iterations", 8);
  private static final int STATEMENTS = Integer.getInteger("tinybase.diff.statements", 60);

  @TempDir Path dir;

  private int queries;
  private int nonEmptyQueries;
  private int agreedFailures;

  /** What a statement did: rows and count, or the fact that it failed. */
  private record Outcome(List<List<Object>> rows, long affected, String error) {
    boolean failed() {
      return error != null;
    }
  }

  @Test
  void randomWorkloadsGiveTheSameAnswersAsSqlite() throws Exception {
    runAll(ITERATIONS, false);
  }

  /** The same workloads through the JDBC driver, which also checks its type and value mapping. */
  @Test
  void randomWorkloadsThroughJdbcGiveTheSameAnswersAsSqlite() throws Exception {
    runAll(JDBC_ITERATIONS, true);
  }

  private void runAll(int iterations, boolean viaJdbc) throws Exception {
    for (int i = 0; i < iterations; i++) {
      long seed = SEED + i;
      try {
        runWorkload(seed, dir.resolve("diff-" + i + ".tbdb"), viaJdbc);
      } catch (AssertionError | RuntimeException e) {
        throw new AssertionError("workload with seed " + seed + " failed: " + e.getMessage(), e);
      }
    }
    System.out.printf(
        "differential: %d queries (%d with rows), %d statements failed on both sides%n",
        queries, nonEmptyQueries, agreedFailures);
    assertThat(nonEmptyQueries).as("queries that returned rows").isGreaterThan(queries / 3);
    assertThat(agreedFailures).as("constraint violations seen on both sides").isPositive();
  }

  private void runWorkload(long seed, Path file, boolean viaJdbc) throws Exception {
    Random random = new Random(seed);
    RandomSql sql = new RandomSql(random);
    List<Table> tables = new ArrayList<>();
    for (int t = 0; t < 2 + random.nextInt(2); t++) {
      tables.add(sql.table("t" + t));
    }
    // A small pool and sort budget so that eviction and external sorting happen.
    Engine.Options options = new Engine.Options(32, 4096, false, 1 << 20);
    try (Connection lite = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      try (Statement s = lite.createStatement()) {
        s.execute("PRAGMA case_sensitive_like = ON");
      }
      List<String> log = new ArrayList<>();
      if (viaJdbc) {
        String url = "jdbc:tinybase:" + file;
        try (Connection mine = DriverManager.getConnection(url)) {
          workload(random, sql, tables, s -> run(mine, s), lite, log);
        }
        try (Connection reopened = DriverManager.getConnection(url)) {
          compareAfterReopen(tables, s -> run(reopened, s), lite, log);
        }
      } else {
        try (Engine mine = Engine.open(file, options)) {
          workload(random, sql, tables, s -> run(mine, s), lite, log);
          mine.verifyIntegrity();
        }
        try (Engine reopened = Engine.open(file, options)) {
          compareAfterReopen(tables, s -> run(reopened, s), lite, log);
        }
      }
    }
  }

  private void workload(
      Random random,
      RandomSql sql,
      List<Table> tables,
      Function<String, Outcome> mine,
      Connection lite,
      List<String> log) {
    {
      for (Table table : tables) {
        both(mine, lite, sql.createTable(table, false), sql.createTable(table, true), log);
        for (int n = 0; n < random.nextInt(3); n++) {
          String index = sql.createIndex(table, n);
          both(mine, lite, index, index, log);
        }
        for (int row = 0; row < 8 + random.nextInt(8); row++) {
          String insert = sql.insert(table);
          both(mine, lite, insert, insert, log);
        }
      }
      boolean analyzes = random.nextInt(3) == 0;
      for (int n = 0; n < STATEMENTS; n++) {
        if (analyzes && random.nextInt(15) == 0) {
          mine.apply("ANALYZE");
          log.add("ANALYZE");
        }
        Table table = tables.get(random.nextInt(tables.size()));
        int pick = random.nextInt(20);
        String statement;
        if (pick < 14) {
          statement = sql.select(tables);
        } else if (pick < 16) {
          statement = sql.insert(table);
        } else if (pick < 18) {
          statement = sql.update(table);
        } else {
          statement = sql.delete(table);
        }
        if (statement == null) {
          continue;
        }
        both(mine, lite, statement, statement, log);
        if (!statement.startsWith("SELECT")) {
          for (Table t : tables) {
            both(mine, lite, RandomSql.dump(t), RandomSql.dump(t), log);
          }
        }
      }
    }
  }

  private void both(
      Function<String, Outcome> mine,
      Connection lite,
      String mySql,
      String liteSql,
      List<String> log) {
    log.add(mySql);
    compare(mySql, mine.apply(mySql), run(lite, liteSql), log);
  }

  private void compareAfterReopen(
      List<Table> tables, Function<String, Outcome> mine, Connection lite, List<String> log) {
    for (Table table : tables) {
      String dump = RandomSql.dump(table);
      compare("after reopen: " + dump, mine.apply(dump), run(lite, dump), log);
    }
  }

  private void compare(String sql, Outcome mine, Outcome expected, List<String> log) {
    String context =
        "\nstatement: "
            + sql
            + "\nTinyBase: "
            + describe(mine)
            + "\nSQLite:   "
            + describe(expected)
            + "\nhistory:\n  "
            + String.join("\n  ", log);
    if (mine.failed() != expected.failed()) {
      fail("one side failed and the other did not" + context);
    }
    if (mine.failed()) {
      agreedFailures++;
      return;
    }
    if (sql.contains("SELECT")) {
      queries++;
      if (!mine.rows().isEmpty()) {
        nonEmptyQueries++;
      }
      if (mine.rows().size() != expected.rows().size()) {
        fail("different number of rows" + context);
      }
      for (int r = 0; r < mine.rows().size(); r++) {
        List<Object> a = mine.rows().get(r);
        List<Object> b = expected.rows().get(r);
        for (int c = 0; c < a.size(); c++) {
          if (!same(a.get(c), b.get(c))) {
            fail("row " + r + " column " + c + " differs" + context);
          }
        }
      }
    } else if (mine.affected() != expected.affected()) {
      fail("different number of affected rows" + context);
    }
  }

  private static boolean same(Object a, Object b) {
    if (a == null || b == null) {
      return a == b;
    }
    if (a instanceof Double x && b instanceof Double y) {
      return Math.abs(x - y) <= 1e-9 * Math.max(1.0, Math.max(Math.abs(x), Math.abs(y)));
    }
    return a.equals(b);
  }

  private static String describe(Outcome outcome) {
    if (outcome.failed()) {
      return "error: " + outcome.error();
    }
    String rows =
        outcome.rows().size() > 12
            ? outcome.rows().subList(0, 12) + " ... (" + outcome.rows().size() + " rows)"
            : outcome.rows().toString();
    return outcome.rows().isEmpty() ? "affected " + outcome.affected() : rows;
  }

  private static Outcome run(Engine engine, String sql) {
    try {
      Result result = engine.execute(sql);
      List<List<Object>> rows = new ArrayList<>();
      for (Object[] row : result.rows()) {
        rows.add(Arrays.stream(row).map(DifferentialTest::normalize).toList());
      }
      return new Outcome(rows, result.affected(), null);
    } catch (SqlException | SqlExecutionException e) {
      return new Outcome(List.of(), 0, e.getMessage());
    }
  }

  private static Outcome run(Connection connection, String sql) {
    try (Statement statement = connection.createStatement()) {
      if (!sql.startsWith("SELECT")) {
        return new Outcome(List.of(), statement.executeUpdate(sql), null);
      }
      List<List<Object>> rows = new ArrayList<>();
      try (ResultSet rs = statement.executeQuery(sql)) {
        int columns = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          List<Object> row = new ArrayList<>();
          for (int c = 1; c <= columns; c++) {
            row.add(normalize(rs.getObject(c)));
          }
          rows.add(row);
        }
      }
      return new Outcome(rows, rows.size(), null);
    } catch (SQLException e) {
      return new Outcome(List.of(), 0, e.getMessage());
    }
  }

  /** SQLite has no BOOL, so booleans are compared as 0 and 1. */
  private static Object normalize(Object value) {
    return switch (value) {
      case null -> null;
      case Boolean b -> b ? 1L : 0L;
      case Integer i -> (long) i;
      default -> value;
    };
  }
}
