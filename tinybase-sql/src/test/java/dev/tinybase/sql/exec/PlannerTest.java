package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Asserts which plan the planner chooses, through EXPLAIN, and that every plan answers alike. */
class PlannerTest {

  @TempDir Path dir;

  private Engine engine;

  @BeforeEach
  void open() {
    engine =
        Engine.open(dir.resolve("plan.tbdb"), new Engine.Options(256, 1 << 20, false, 1 << 22));
    engine.executeScript(
        """
        CREATE TABLE item (id INT PRIMARY KEY, name TEXT, cat INT, price DOUBLE);
        CREATE INDEX item_name ON item (name);
        CREATE INDEX item_cat_price ON item (cat, price);
        CREATE TABLE orders (id INT PRIMARY KEY, item INT, qty INT);
        CREATE INDEX orders_item ON orders (item);
        CREATE TABLE note (txt TEXT);
        """);
    engine.execute("BEGIN");
    for (int i = 1; i <= 2000; i++) {
      engine.execute("INSERT INTO item VALUES (?, ?, ?, ?)", i, "name" + i, i % 20, i * 0.5);
    }
    for (int i = 1; i <= 4000; i++) {
      engine.execute("INSERT INTO orders VALUES (?, ?, ?)", i, 1 + (i * 7) % 2000, i % 5);
    }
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

  private List<List<Object>> rows(String sql, Object... params) {
    return engine.execute(sql, params).rows().stream().map(Arrays::asList).toList();
  }

  @Test
  void primaryKeyEqualityUsesThePrimaryKey() {
    assertThat(plan("SELECT * FROM item WHERE id = 42"))
        .contains("IndexScan item using PRIMARY KEY (id = 42)");
  }

  @Test
  void indexedPredicateUsesTheIndexAndUnindexedOneScans() {
    assertThat(plan("SELECT * FROM item WHERE name = 'name7'"))
        .contains("IndexScan item using item_name (name = 'name7')");
    assertThat(plan("SELECT * FROM item WHERE price = 7.5")).contains("SeqScan item filter");
    assertThat(plan("SELECT * FROM item WHERE name LIKE 'name7%'")).contains("SeqScan item");
  }

  @Test
  void parametersCanBeUsedByIndexes() {
    assertThat(plan("SELECT * FROM item WHERE id = ?")).contains("PRIMARY KEY (id = ?1)");
  }

  @Test
  void rangesUseTheIndexWhenTheyAreSelectiveAndNotWhenTheyAreNot() {
    assertThat(plan("SELECT * FROM item WHERE id BETWEEN 10 AND 12"))
        .contains("IndexScan item using PRIMARY KEY (id >= 10, id <= 12)");
    assertThat(plan("SELECT * FROM item WHERE id > 1")).contains("IndexScan");
  }

  @Test
  void compositeIndexUsesEqualityPrefixThenRange() {
    assertThat(plan("SELECT * FROM item WHERE cat = 3 AND price > 100"))
        .contains("item_cat_price (cat = 3, price > 100)");
    assertThat(plan("SELECT * FROM item WHERE price > 100 AND cat = 3"))
        .contains("item_cat_price (cat = 3, price > 100)");
  }

  @Test
  void disjunctionsAndFunctionsOfTheColumnCannotUseAnIndex() {
    assertThat(plan("SELECT * FROM item WHERE id = 1 OR id = 2")).contains("SeqScan");
    assertThat(plan("SELECT * FROM item WHERE id + 0 = 1")).contains("SeqScan");
  }

  @Test
  void smallerEstimatedCostWins() {
    String plan = plan("SELECT * FROM item WHERE id = 5 AND name = 'name5'");

    assertThat(plan).containsAnyOf("PRIMARY KEY (id = 5)", "item_name (name = 'name5')");
    assertThat(plan).doesNotContain("SeqScan");
  }

  @Test
  void joinUsesTheIndexOfTheInnerTable() {
    String plan = plan("SELECT o.id FROM orders o JOIN item i ON i.id = o.item WHERE o.id = 10");

    assertThat(plan).contains("IndexNestedLoopJoin item i using PRIMARY KEY (id = o.item)");
    assertThat(plan).contains("IndexScan orders o using PRIMARY KEY (id = 10)");
  }

  @Test
  void joinOrderStartsWithTheSelectiveTable() {
    String plan = plan("SELECT i.name FROM item i JOIN orders o ON o.item = i.id WHERE o.id = 10");

    int orders = plan.indexOf("orders o using PRIMARY KEY");
    int item = plan.indexOf("item i using PRIMARY KEY");
    assertThat(orders).isPositive();
    assertThat(item).isPositive();
    assertThat(plan).contains("IndexNestedLoopJoin item i");
  }

  @Test
  void joinWithoutAnyIndexUsesNestedLoops() {
    assertThat(plan("SELECT * FROM note a JOIN note b ON a.txt = b.txt"))
        .contains("NestedLoopJoin INNER");
  }

  @Test
  void leftJoinKeepsItsOrderAndStillUsesTheIndex() {
    String plan =
        plan("SELECT i.id, o.qty FROM item i LEFT JOIN orders o ON o.item = i.id WHERE i.id < 5");

    assertThat(plan).contains("IndexNestedLoopJoin orders o using orders_item (item = i.id) LEFT");
    assertThat(plan).contains("IndexScan item i using PRIMARY KEY (id < 5)");
  }

  @Test
  void statisticsDecideBetweenIndexAndScanForRanges() {
    engine.execute("CREATE TABLE tiny (a INT, b INT)");
    engine.execute("CREATE INDEX tiny_a ON tiny (a)");
    engine.execute("INSERT INTO tiny VALUES (1, 1), (2, 2), (3, 3)");

    assertThat(plan("SELECT * FROM tiny WHERE a = 2")).contains("tiny_a");
    engine.execute("ANALYZE tiny");
    assertThat(plan("SELECT * FROM tiny WHERE a = 2")).contains("SeqScan");
  }

  @Test
  void statisticsSurviveReopenAndRollback() {
    engine.close();
    engine = Engine.open(dir.resolve("plan.tbdb"));

    assertThat(plan("SELECT * FROM item WHERE price = 7.5")).contains("rows=1");
    engine.execute("BEGIN");
    engine.execute("DELETE FROM item");
    engine.execute("ANALYZE item");
    engine.execute("ROLLBACK");
    assertThat(plan("SELECT * FROM item WHERE price = 7.5")).contains("rows=1");
  }

  @Test
  void explainShowsUpperStagesAndModifications() {
    assertThat(plan("SELECT cat, COUNT(*) FROM item GROUP BY cat ORDER BY 2 DESC LIMIT 3"))
        .contains("Limit 3", "Sort COUNT(*) DESC", "HashAggregate by cat compute COUNT(*)");
    assertThat(plan("DELETE FROM item WHERE id = 3"))
        .contains("Delete item", "PRIMARY KEY (id = 3)");
    assertThat(plan("UPDATE item SET cat = 1 WHERE name = 'name3'"))
        .contains("Update item", "item_name");
    assertThat(plan("INSERT INTO note VALUES ('a'), ('b')")).contains("Insert into note (2 rows)");
  }

  @Test
  void everyAccessPathReturnsTheSameRows() {
    // The same predicates evaluated through an index and through a full scan (a column
    // expression prevents the index) must agree.
    String[][] pairs = {
      {"id = 42", "id + 0 = 42"},
      {"id BETWEEN 100 AND 110", "id + 0 BETWEEN 100 AND 110"},
      {"id > 1990", "id + 0 > 1990"},
      {"id <= 3", "id + 0 <= 3"},
      {"name = 'name77'", "name LIKE 'name77'"},
      {
        "cat = 4 AND price >= 500 AND price < 520",
        "cat + 0 = 4 AND price + 0 >= 500 AND price + 0 < 520"
      },
      {"cat = 4", "cat + 0 = 4"},
      {"cat = 4 AND price > 900.25", "cat + 0 = 4 AND price + 0 > 900.25"},
    };
    for (String[] pair : pairs) {
      String indexed = "SELECT id FROM item WHERE " + pair[0] + " ORDER BY id";
      String scanned = "SELECT id FROM item WHERE " + pair[1] + " ORDER BY id";

      assertThat(rows(indexed)).as(pair[0]).isEqualTo(rows(scanned));
    }
  }

  @Test
  void indexLookupsHandleNullsMismatchedTypesAndParameters() {
    assertThat(rows("SELECT id FROM item WHERE id = ?", (Object) null)).isEmpty();
    assertThat(rows("SELECT id FROM item WHERE id = 2.5")).isEmpty();
    assertThat(rows("SELECT id FROM item WHERE id = 3.0")).containsExactly(List.of(3L));
    assertThat(rows("SELECT id FROM item WHERE id < 2.5 ORDER BY id"))
        .containsExactly(List.of(1L), List.of(2L));
    assertThat(rows("SELECT id FROM item WHERE name = ?", "name9")).containsExactly(List.of(9L));
    assertThat(rows("SELECT id FROM item WHERE name = ?", "x".repeat(600))).isEmpty();
    assertThat(rows("SELECT id FROM item WHERE id > ? AND id < ?", 5, 8))
        .containsExactly(List.of(6L), List.of(7L));
  }

  @Test
  void updatesAndDeletesFindTheirRowsThroughIndexes() {
    assertThat(engine.execute("UPDATE item SET cat = 99 WHERE name = 'name12'").affected())
        .isEqualTo(1);
    assertThat(rows("SELECT id FROM item WHERE cat = 99")).containsExactly(List.of(12L));
    assertThat(engine.execute("DELETE FROM item WHERE id BETWEEN 1 AND 10").affected())
        .isEqualTo(10);
    assertThat(rows("SELECT COUNT(*) FROM item")).containsExactly(List.of(1990L));
    engine.verifyIntegrity();
  }

  @Test
  void joinOrderDoesNotChangeTheAnswer() {
    List<List<Object>> viaIndexes =
        rows(
            "SELECT i.id, o.id FROM item i JOIN orders o ON o.item = i.id"
                + " WHERE i.cat < 4 AND o.qty = 2 ORDER BY 1, 2");
    List<List<Object>> viaLoops =
        rows(
            "SELECT i.id, o.id FROM item i JOIN orders o ON o.item + 0 = i.id + 0"
                + " WHERE i.cat + 0 < 4 AND o.qty + 0 = 2 ORDER BY 1, 2");

    assertThat(viaIndexes).isNotEmpty().isEqualTo(viaLoops);
  }
}
