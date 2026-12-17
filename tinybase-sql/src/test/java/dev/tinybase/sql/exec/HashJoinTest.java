package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checks when the planner picks a hash join, and that it returns exactly the rows that nested loops
 * return. A condition that is no equality (here {@code a <= b AND a >= b}) keeps the planner from
 * using a hash join and so gives the reference answer.
 */
class HashJoinTest {

  @TempDir Path dir;

  private Engine engine;

  @BeforeEach
  void open() {
    engine =
        Engine.open(dir.resolve("hash.tbdb"), new Engine.Options(256, 1 << 20, false, 1 << 22));
    engine.executeScript(
        """
        CREATE TABLE big (id INT PRIMARY KEY, k INT, d DOUBLE, s TEXT, g INT);
        CREATE TABLE other (id INT PRIMARY KEY, k INT, d DOUBLE, s TEXT, g INT);
        CREATE TABLE tiny (id INT PRIMARY KEY, k INT);
        CREATE TABLE indexed (id INT PRIMARY KEY, k INT);
        CREATE INDEX indexed_k ON indexed (k);
        """);
    engine.execute("BEGIN");
    for (int i = 1; i <= 3000; i++) {
      engine.execute(
          "INSERT INTO big VALUES (?, ?, ?, ?, ?)", i, i % 500, i % 50, "s" + i % 40, i % 7);
    }
    for (int i = 1; i <= 2000; i++) {
      engine.execute(
          "INSERT INTO other VALUES (?, ?, ?, ?, ?)", i, i % 700, i % 25, "s" + i % 30, i % 5);
      engine.execute("INSERT INTO indexed VALUES (?, ?)", i, i % 1000);
    }
    engine.execute("INSERT INTO tiny VALUES (1, 1), (2, 2)");
    engine.execute("COMMIT");
    engine.execute("ANALYZE");
  }

  @AfterEach
  void close() {
    engine.close();
  }

  private String plan(String sql, Object... params) {
    return String.join(
        "\n",
        engine.execute("EXPLAIN " + sql, params).rows().stream().map(r -> (String) r[0]).toList());
  }

  private List<List<Object>> rows(String sql) {
    return engine.execute(sql).rows().stream()
        .map(Arrays::asList)
        .sorted(Comparator.comparing(Object::toString))
        .toList();
  }

  @Test
  void equalityBetweenTablesWithoutIndexesUsesAHashJoin() {
    assertThat(plan("SELECT * FROM big b JOIN other o ON b.k = o.k"))
        .contains("HashJoin INNER on")
        .doesNotContain("NestedLoopJoin");
  }

  @Test
  void everyEqualityOfTheConditionBecomesAKeyAndTheRestIsResidual() {
    String plan =
        plan(
            "SELECT * FROM big b JOIN other o ON b.k = o.k AND o.s = b.s AND b.id < o.id"
                + " WHERE b.g = 3");

    assertThat(plan).contains("HashJoin INNER on").contains(" AND ").contains("residual");
  }

  @Test
  void leftJoinsCanUseAHashJoinToo() {
    assertThat(plan("SELECT * FROM big b LEFT JOIN other o ON b.k = o.k AND o.g > 1"))
        .contains("HashJoin LEFT on b.k = o.k residual (o.g > 1)");
  }

  @Test
  void conditionsThatAreNoEqualityKeepNestedLoops() {
    assertThat(plan("SELECT * FROM big b JOIN other o ON b.k < o.k"))
        .contains("NestedLoopJoin INNER")
        .doesNotContain("HashJoin");
    assertThat(plan("SELECT * FROM big b JOIN other o ON b.k <= o.k AND b.k >= o.k"))
        .contains("NestedLoopJoin INNER");
    assertThat(plan("SELECT * FROM big b JOIN other o ON b.k + o.k = 5"))
        .contains("NestedLoopJoin INNER");
  }

  @Test
  void theSmallerInputIsHashedAndAnIndexOnASelectiveLookupIsStillCheaper() {
    String plan = plan("SELECT * FROM tiny t JOIN big b ON t.k = b.k");
    // The table that is built into the hash table is the second child: the two-row one.
    assertThat(plan).contains("HashJoin INNER on");
    assertThat(plan.indexOf("SeqScan big")).isPositive().isLessThan(plan.indexOf("SeqScan tiny"));
    assertThat(plan("SELECT * FROM tiny t JOIN indexed i ON t.k = i.k"))
        .contains("IndexNestedLoopJoin indexed i using indexed_k");
  }

  @Test
  void parameterValuesDecideBetweenHashAndIndexJoin() {
    String sql = "SELECT * FROM big b JOIN indexed i ON b.k = i.k WHERE b.id BETWEEN ? AND ?";

    // Five outer rows are five index lookups; hashing the 2,000 rows of `indexed` would cost more.
    assertThat(plan(sql, 10, 14)).contains("IndexNestedLoopJoin indexed i using indexed_k");
    // Every outer row is a lookup, which makes reading `indexed` once and hashing it cheaper.
    assertThat(plan(sql, 1, 3000)).contains("HashJoin INNER on");
  }

  @Test
  void expressionsOnEitherSideCanBeKeys() {
    assertThat(plan("SELECT * FROM big b JOIN other o ON b.k + 1 = o.k * 2"))
        .contains("HashJoin INNER on");
  }

  private static final String NOT_EQUAL_BUT_SAME =
      "%1$s <= %2$s AND %1$s >= %2$s"; // the same rows as %1$s = %2$s, but never a hash join

  private void sameRows(String hashed, String looped) {
    assertThat(plan(hashed)).as(hashed).contains("HashJoin");
    assertThat(plan(looped)).as(looped).contains("NestedLoopJoin").doesNotContain("HashJoin");
    assertThat(rows(hashed)).as(hashed).isNotEmpty().isEqualTo(rows(looped));
  }

  private static String same(String a, String b) {
    return String.format(NOT_EQUAL_BUT_SAME, a, b);
  }

  @Test
  void hashJoinsReturnTheRowsOfNestedLoops() {
    sameRows(
        "SELECT b.id, o.id FROM big b JOIN other o ON b.k = o.k",
        "SELECT b.id, o.id FROM big b JOIN other o ON " + same("b.k", "o.k"));
    sameRows(
        "SELECT b.id, o.id FROM big b JOIN other o ON b.s = o.s AND b.g = o.g",
        "SELECT b.id, o.id FROM big b JOIN other o ON "
            + same("b.s", "o.s")
            + " AND "
            + same("b.g", "o.g"));
    sameRows(
        "SELECT b.id, o.id FROM big b JOIN other o ON b.k = o.k AND b.id < o.id WHERE b.g = 2",
        "SELECT b.id, o.id FROM big b JOIN other o ON "
            + same("b.k", "o.k")
            + " AND b.id < o.id WHERE b.g = 2");
  }

  @Test
  void integerAndDoubleKeysMatchAsNumbers() {
    sameRows(
        "SELECT b.id, o.id FROM big b JOIN other o ON b.k = o.d",
        "SELECT b.id, o.id FROM big b JOIN other o ON " + same("b.k", "o.d"));
    sameRows(
        "SELECT b.id, o.id FROM big b JOIN other o ON o.d = b.d",
        "SELECT b.id, o.id FROM big b JOIN other o ON " + same("o.d", "b.d"));
  }

  @Test
  void nullKeysNeverMatchAndLeftJoinsKeepUnmatchedRows() {
    engine.executeScript(
        """
        CREATE TABLE l (id INT PRIMARY KEY, k INT, name TEXT);
        CREATE TABLE r (id INT PRIMARY KEY, k INT, note TEXT);
        INSERT INTO l VALUES (1, 10, 'a'), (2, NULL, 'b'), (3, 30, 'c'), (4, 10, 'd');
        INSERT INTO r VALUES (1, 10, 'x'), (2, NULL, 'y'), (3, 10, 'z'), (4, 99, 'w');
        """);
    engine.execute("ANALYZE");
    String hashedInner = "SELECT l.id, r.id FROM l JOIN r ON l.k = r.k ORDER BY 1, 2";
    String hashedLeft = "SELECT l.id, r.id FROM l LEFT JOIN r ON l.k = r.k ORDER BY 1, 2";

    // The planner may prefer nested loops for tables this small; the answers must hold anyway.
    assertThat(rows(hashedInner))
        .containsExactlyInAnyOrder(
            List.of(1L, 1L), List.of(1L, 3L), List.of(4L, 1L), List.of(4L, 3L));
    assertThat(rows(hashedLeft))
        .containsExactlyInAnyOrder(
            List.of(1L, 1L),
            List.of(1L, 3L),
            Arrays.asList(2L, null),
            Arrays.asList(3L, null),
            List.of(4L, 1L),
            List.of(4L, 3L));
  }

  @Test
  void emptyInputsGiveNoRowsOrOnlyUnmatchedLeftRows() {
    engine.execute("CREATE TABLE nothing (id INT PRIMARY KEY, k INT)");
    assertThat(rows("SELECT * FROM big b JOIN nothing n ON b.k = n.k")).isEmpty();
    assertThat(rows("SELECT * FROM nothing n JOIN big b ON b.k = n.k")).isEmpty();
    assertThat(rows("SELECT b.id, n.id FROM big b LEFT JOIN nothing n ON b.k = n.k"))
        .hasSize(3000)
        .allSatisfy(row -> assertThat(row.get(1)).isNull());
  }

  @Test
  void aHashJoinWorksWithParametersAndAbovesTheJoinStages() {
    List<List<Object>> viaParameter =
        engine
            .execute(
                "SELECT o.g, COUNT(*) FROM big b JOIN other o ON b.k = o.k WHERE b.g = ?"
                    + " GROUP BY o.g ORDER BY o.g",
                3)
            .rows()
            .stream()
            .map(Arrays::asList)
            .toList();
    List<List<Object>> viaLoops =
        rows(
            "SELECT o.g, COUNT(*) FROM big b JOIN other o ON "
                + same("b.k", "o.k")
                + " WHERE b.g = 3 GROUP BY o.g ORDER BY o.g");

    assertThat(viaParameter).isNotEmpty();
    assertThat(viaParameter).containsExactlyInAnyOrderElementsOf(viaLoops);
  }

  @Test
  void threeTableJoinsMixHashAndIndexJoinsCorrectly() {
    String hashed =
        "SELECT b.id, o.id, i.id FROM big b JOIN other o ON b.k = o.k JOIN indexed i ON i.k = o.k"
            + " WHERE b.g = 1 AND o.g = 1 AND i.id < 50";
    String looped =
        "SELECT b.id, o.id, i.id FROM big b JOIN other o ON "
            + same("b.k", "o.k")
            + " JOIN indexed i ON "
            + same("i.k", "o.k")
            + " WHERE b.g = 1 AND o.g = 1 AND i.id < 50";

    assertThat(rows(hashed)).isNotEmpty().isEqualTo(rows(looped));
  }

  @Test
  void randomDataAndJoinsAgreeWithNestedLoops() {
    Random random = new Random(42);
    for (int round = 0; round < 40; round++) {
      engine.executeScript("DROP TABLE IF EXISTS ra; DROP TABLE IF EXISTS rb;");
      engine.execute("CREATE TABLE ra (id INT PRIMARY KEY, i INT, d DOUBLE, t TEXT)");
      engine.execute("CREATE TABLE rb (id INT PRIMARY KEY, i INT, d DOUBLE, t TEXT)");
      engine.execute("BEGIN");
      for (String table : new String[] {"ra", "rb"}) {
        int count = random.nextInt(400);
        for (int id = 1; id <= count; id++) {
          engine.execute(
              "INSERT INTO " + table + " VALUES (?, ?, ?, ?)",
              id,
              random.nextInt(5) == 0 ? null : (long) random.nextInt(30),
              random.nextInt(5) == 0 ? null : random.nextInt(30) / 2.0,
              random.nextInt(5) == 0 ? null : "t" + random.nextInt(15));
        }
      }
      engine.execute("COMMIT");
      engine.execute("ANALYZE");

      String[][] keys = {{"i", "i"}, {"i", "d"}, {"d", "d"}, {"t", "t"}, {"i", "id"}};
      String[] kinds = {"JOIN", "LEFT JOIN"};
      String[] extras = {"", " AND ra.id < rb.id", " AND rb.i > 10", " AND ra.t <> rb.t"};
      String[] key = keys[random.nextInt(keys.length)];
      String kind = kinds[random.nextInt(kinds.length)];
      String extra = extras[random.nextInt(extras.length)];
      String on = "ra." + key[0] + " = rb." + key[1];
      String hashed = "SELECT ra.id, rb.id FROM ra " + kind + " rb ON " + on + extra;
      String looped =
          "SELECT ra.id, rb.id FROM ra "
              + kind
              + " rb ON "
              + same("ra." + key[0], "rb." + key[1])
              + extra;

      assertThat(rows(hashed)).as("round %d: %s", round, hashed).isEqualTo(rows(looped));
    }
    engine.verifyIntegrity();
  }
}
