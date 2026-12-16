package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.SqlBindException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EngineTest {

  @TempDir Path dir;

  private Engine engine;

  @BeforeEach
  void open() {
    engine = Engine.open(dir.resolve("test.tbdb"));
  }

  @AfterEach
  void close() {
    engine.close();
  }

  private List<List<Object>> query(String sql, Object... params) {
    return engine.execute(sql, params).rows().stream().map(Arrays::asList).toList();
  }

  private void people() {
    engine.executeScript(
        """
        CREATE TABLE person (id INT PRIMARY KEY, name TEXT NOT NULL, age INT, city TEXT);
        INSERT INTO person VALUES
          (1, 'Ada', 36, 'London'), (2, 'Bob', 25, 'Paris'), (3, 'Cy', NULL, 'London'),
          (4, 'Di', 25, NULL), (5, 'Ed', 41, 'Paris');
        """);
  }

  @Test
  void selectWithoutFrom() {
    assertThat(query("SELECT 1 + 2, 'x', NULL, 7 / 2, 7.0 / 2, 7 % 4"))
        .containsExactly(Arrays.asList(3L, "x", null, 3L, 3.5, 3L));
  }

  @Test
  void divisionByZeroIsNull() {
    assertThat(query("SELECT 1 / 0, 1 % 0, 1.5 / 0"))
        .containsExactly(Arrays.asList(null, null, null));
  }

  @Test
  void insertAndSelectWithWhereOrderAndLimit() {
    people();

    assertThat(query("SELECT name FROM person WHERE age >= 25 ORDER BY age DESC, name LIMIT 3"))
        .containsExactly(List.of("Ed"), List.of("Ada"), List.of("Bob"));
    assertThat(query("SELECT id FROM person ORDER BY id LIMIT 2 OFFSET 1"))
        .containsExactly(List.of(2L), List.of(3L));
  }

  @Test
  void nullsSortFirstAscendingAndLastDescending() {
    people();

    assertThat(query("SELECT age FROM person ORDER BY age, id").get(0))
        .containsExactly((Object) null);
    assertThat(query("SELECT age FROM person ORDER BY age DESC, id").get(4))
        .containsExactly((Object) null);
  }

  @Test
  void threeValuedLogic() {
    people();

    assertThat(query("SELECT id FROM person WHERE age = 25 OR age <> 25 ORDER BY id")).hasSize(4);
    assertThat(query("SELECT id FROM person WHERE NOT (age = 25) ORDER BY id"))
        .containsExactly(List.of(1L), List.of(5L));
    assertThat(query("SELECT id FROM person WHERE age IS NULL")).containsExactly(List.of(3L));
    assertThat(query("SELECT NULL AND FALSE, NULL OR TRUE, NULL AND TRUE, NULL = NULL"))
        .containsExactly(Arrays.asList(false, true, null, null));
  }

  @Test
  void likeInAndBetween() {
    people();

    assertThat(query("SELECT name FROM person WHERE name LIKE '_d%' ORDER BY id"))
        .containsExactly(List.of("Ada"), List.of("Ed"));
    assertThat(query("SELECT name FROM person WHERE name LIKE 'a%'")).isEmpty();
    assertThat(query("SELECT id FROM person WHERE id IN (2, 4, 9) ORDER BY id"))
        .containsExactly(List.of(2L), List.of(4L));
    assertThat(query("SELECT id FROM person WHERE id NOT IN (1, 2, 3) ORDER BY id"))
        .containsExactly(List.of(4L), List.of(5L));
    assertThat(query("SELECT id FROM person WHERE age BETWEEN 25 AND 36 ORDER BY id"))
        .containsExactly(List.of(1L), List.of(2L), List.of(4L));
    assertThat(query("SELECT 1 IN (2, NULL), 1 NOT IN (2, NULL), 1 IN (1, NULL)"))
        .containsExactly(Arrays.asList(null, null, true));
  }

  @Test
  void distinctAndAggregates() {
    people();

    assertThat(query("SELECT DISTINCT age FROM person ORDER BY age"))
        .containsExactly(Arrays.asList((Object) null), List.of(25L), List.of(36L), List.of(41L));
    assertThat(
            query(
                "SELECT COUNT(*), COUNT(age), COUNT(DISTINCT age), SUM(age), MIN(age), MAX(age) FROM person"))
        .containsExactly(Arrays.asList(5L, 4L, 3L, 127L, 25L, 41L));
    assertThat(query("SELECT AVG(age) FROM person")).containsExactly(List.of(31.75));
  }

  @Test
  void aggregatesOverEmptyInputGiveOneRow() {
    people();

    assertThat(query("SELECT COUNT(*), SUM(age), AVG(age), MAX(age) FROM person WHERE id > 99"))
        .containsExactly(Arrays.asList(0L, null, null, null));
    assertThat(query("SELECT city, COUNT(*) FROM person WHERE id > 99 GROUP BY city")).isEmpty();
  }

  @Test
  void groupByHavingAndOrderByAggregate() {
    people();

    assertThat(
            query(
                "SELECT city, COUNT(*) AS n, SUM(age) FROM person GROUP BY city HAVING COUNT(*) > 1"
                    + " ORDER BY n DESC, city"))
        .containsExactly(Arrays.asList("London", 2L, 36L), Arrays.asList("Paris", 2L, 66L));
    assertThat(query("SELECT city, COUNT(*) FROM person GROUP BY city ORDER BY city"))
        .containsExactly(
            Arrays.asList(null, 1L), Arrays.asList("London", 2L), Arrays.asList("Paris", 2L));
    assertThat(query("SELECT age + 1, COUNT(*) FROM person GROUP BY age + 1 ORDER BY 1"))
        .hasSize(4);
  }

  @Test
  void innerAndLeftJoin() {
    people();
    engine.executeScript(
        """
        CREATE TABLE pet (owner INT, pet TEXT);
        INSERT INTO pet VALUES (1, 'cat'), (1, 'dog'), (2, 'fish'), (9, 'ghost');
        """);

    assertThat(
            query(
                "SELECT p.name, t.pet FROM person p JOIN pet t ON t.owner = p.id ORDER BY p.id,"
                    + " t.pet"))
        .containsExactly(List.of("Ada", "cat"), List.of("Ada", "dog"), List.of("Bob", "fish"));
    assertThat(
            query(
                "SELECT p.name, t.pet FROM person p LEFT JOIN pet t ON t.owner = p.id"
                    + " ORDER BY p.id, t.pet"))
        .containsExactly(
            List.of("Ada", "cat"),
            List.of("Ada", "dog"),
            List.of("Bob", "fish"),
            Arrays.asList("Cy", null),
            Arrays.asList("Di", null),
            Arrays.asList("Ed", null));
    assertThat(
            query(
                "SELECT p.name, COUNT(t.pet) FROM person p LEFT JOIN pet t ON t.owner = p.id"
                    + " GROUP BY p.name ORDER BY p.name"))
        .containsExactly(
            List.of("Ada", 2L),
            List.of("Bob", 1L),
            List.of("Cy", 0L),
            List.of("Di", 0L),
            List.of("Ed", 0L));
  }

  @Test
  void threeWayJoin() {
    engine.executeScript(
        """
        CREATE TABLE a (x INT); CREATE TABLE b (x INT); CREATE TABLE c (x INT);
        INSERT INTO a VALUES (1), (2), (3);
        INSERT INTO b VALUES (2), (3), (4);
        INSERT INTO c VALUES (3), (4), (5);
        """);

    assertThat(query("SELECT a.x FROM a JOIN b ON a.x = b.x JOIN c ON b.x = c.x"))
        .containsExactly(List.of(3L));
  }

  @Test
  void parametersAreBoundByPosition() {
    people();

    assertThat(query("SELECT name FROM person WHERE age = ? AND city = ?", 25, "Paris"))
        .containsExactly(List.of("Bob"));
    assertThat(query("SELECT id FROM person ORDER BY id LIMIT ?", 1)).containsExactly(List.of(1L));
    assertThatThrownBy(() -> query("SELECT ?"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("parameter ?1");
    assertThatThrownBy(() -> engine.execute("SELECT ?", new Object()))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("unsupported value");
  }

  @Test
  void updateAndDelete() {
    people();

    assertThat(engine.execute("UPDATE person SET age = age + 1 WHERE city = 'London'").affected())
        .isEqualTo(2);
    assertThat(query("SELECT age FROM person WHERE id IN (1, 3) ORDER BY id"))
        .containsExactly(List.of(37L), Arrays.asList((Object) null));
    assertThat(engine.execute("DELETE FROM person WHERE age IS NULL OR age > 40").affected())
        .isEqualTo(2);
    assertThat(query("SELECT COUNT(*) FROM person")).containsExactly(List.of(3L));
    assertThat(engine.execute("DELETE FROM person").affected()).isEqualTo(3);
    assertThat(query("SELECT COUNT(*) FROM person")).containsExactly(List.of(0L));
  }

  @Test
  void updateMayChangeThePrimaryKey() {
    people();

    engine.execute("UPDATE person SET id = id + 10");

    assertThat(query("SELECT id FROM person ORDER BY id"))
        .hasSize(5)
        .first()
        .isEqualTo(List.of(11L));
    engine.verifyIntegrity();
  }

  @Test
  void primaryKeyAndNotNullAreEnforced() {
    people();

    assertThatThrownBy(() -> engine.execute("INSERT INTO person VALUES (1, 'Dup', 1, 'X')"))
        .isInstanceOf(ConstraintViolationException.class)
        .hasMessageContaining("duplicate primary key");
    assertThatThrownBy(() -> engine.execute("INSERT INTO person VALUES (9, NULL, 1, 'X')"))
        .isInstanceOf(SqlBindException.class)
        .hasMessageContaining("NOT NULL");
    assertThatThrownBy(
            () -> engine.execute("INSERT INTO person VALUES (?, 'N', 1, 'X')", (Object) null))
        .isInstanceOf(ConstraintViolationException.class);
  }

  @Test
  void failedStatementsLeaveNoTrace() {
    people();
    engine.execute("CREATE UNIQUE INDEX person_name ON person (name)");

    assertThatThrownBy(
            () ->
                engine.execute(
                    "INSERT INTO person VALUES (10, 'New', 1, 'X'), (11, 'Ada', 1, 'X'),"
                        + " (12, 'Later', 1, 'X')"))
        .isInstanceOf(ConstraintViolationException.class);
    assertThatThrownBy(() -> engine.execute("UPDATE person SET name = 'Same'"))
        .isInstanceOf(ConstraintViolationException.class);
    assertThatThrownBy(() -> engine.execute("UPDATE person SET id = 1"))
        .isInstanceOf(ConstraintViolationException.class);

    assertThat(query("SELECT COUNT(*) FROM person")).containsExactly(List.of(5L));
    assertThat(query("SELECT name FROM person ORDER BY id").get(0)).containsExactly("Ada");
    engine.verifyIntegrity();
  }

  @Test
  void uniqueConstraintAllowsManyNulls() {
    engine.executeScript(
        "CREATE TABLE u (a INT, b TEXT UNIQUE); INSERT INTO u VALUES (1, NULL), (2, NULL), (3, 'x');");

    assertThatThrownBy(() -> engine.execute("INSERT INTO u VALUES (4, 'x')"))
        .isInstanceOf(ConstraintViolationException.class)
        .hasMessageContaining("unique constraint");
    assertThat(query("SELECT COUNT(*) FROM u")).containsExactly(List.of(3L));
    assertThatThrownBy(() -> engine.execute("DROP INDEX \"$uq_u_0\""))
        .isInstanceOf(SqlExecutionException.class);
  }

  @Test
  void tablesWithoutPrimaryKeyKeepDuplicatesAndInsertionOrder() {
    engine.executeScript(
        "CREATE TABLE log (msg TEXT); INSERT INTO log VALUES ('b'), ('a'), ('b');");
    engine.execute("DELETE FROM log WHERE msg = 'a'");
    engine.execute("INSERT INTO log VALUES ('c')");

    assertThat(query("SELECT msg FROM log"))
        .containsExactly(List.of("b"), List.of("b"), List.of("c"));
  }

  @Test
  void compositePrimaryKeySortsByColumns() {
    engine.executeScript(
        "CREATE TABLE kv (a INT, b TEXT, v INT, PRIMARY KEY (a, b));"
            + " INSERT INTO kv VALUES (2, 'x', 1), (1, 'z', 2), (1, 'a', 3), (-5, 'm', 4);");

    assertThat(query("SELECT v FROM kv"))
        .containsExactly(List.of(4L), List.of(3L), List.of(2L), List.of(1L));
  }

  @Test
  void typeCoercionOnStore() {
    engine.executeScript("CREATE TABLE t (d DOUBLE, b BOOL); INSERT INTO t VALUES (1, TRUE);");

    assertThat(query("SELECT d, b FROM t")).containsExactly(Arrays.asList(1.0, true));
    assertThatThrownBy(() -> engine.execute("INSERT INTO t VALUES (?, TRUE)", "text"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("cannot store");
  }

  @Test
  void integerOverflowIsAnError() {
    assertThatThrownBy(() -> engine.execute("SELECT 9223372036854775807 + 1"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessage("integer overflow");
  }

  @Test
  void indexesAreMaintainedAndDroppable() {
    people();
    engine.execute("CREATE INDEX person_age ON person (age, name)");
    engine.execute("UPDATE person SET age = 99 WHERE id = 2");
    engine.execute("DELETE FROM person WHERE id = 3");
    engine.execute("INSERT INTO person VALUES (6, 'Fay', 7, 'Rome')");

    engine.verifyIntegrity();
    engine.execute("DROP INDEX person_age");
    engine.execute("DROP INDEX IF EXISTS person_age");
    assertThat(query("SELECT COUNT(*) FROM person")).containsExactly(List.of(5L));
  }

  @Test
  void uniqueIndexCannotBeBuiltOverDuplicates() {
    people();

    assertThatThrownBy(() -> engine.execute("CREATE UNIQUE INDEX bad ON person (city)"))
        .isInstanceOf(ConstraintViolationException.class);
    engine.execute("CREATE INDEX ok ON person (city)");
    engine.verifyIntegrity();
  }

  @Test
  void dropTableFreesItsPagesForReuse() {
    engine.execute("CREATE TABLE big (id INT PRIMARY KEY, s TEXT)");
    String filler = "x".repeat(200);
    for (int i = 0; i < 500; i++) {
      engine.execute("INSERT INTO big VALUES (?, ?)", i, filler);
    }
    engine.flush();
    long size = dir.resolve("test.tbdb").toFile().length();

    engine.execute("DROP TABLE big");
    engine.execute("CREATE TABLE big (id INT PRIMARY KEY, s TEXT)");
    for (int i = 0; i < 500; i++) {
      engine.execute("INSERT INTO big VALUES (?, ?)", i, filler);
    }
    engine.flush();

    assertThat(dir.resolve("test.tbdb").toFile().length()).isEqualTo(size);
  }

  @Test
  void ifNotExistsAndIfExistsAreNoOps() {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("CREATE TABLE IF NOT EXISTS t (a INT)");
    engine.execute("DROP TABLE IF EXISTS nothing");

    assertThatThrownBy(() -> engine.execute("CREATE TABLE t (a INT)"))
        .isInstanceOf(SqlBindException.class);
  }

  @Test
  void unsupportedStatementsSayWhen() {
    assertThatThrownBy(() -> engine.execute("BEGIN"))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("milestone 5");
    engine.execute("CREATE TABLE t (a INT)");
    assertThatThrownBy(() -> engine.execute("EXPLAIN SELECT * FROM t"))
        .hasMessageContaining("milestone 6");
    assertThatThrownBy(() -> engine.execute("ANALYZE")).hasMessageContaining("milestone 6");
  }

  @Test
  void dataAndSchemaSurviveReopen() {
    people();
    engine.execute("CREATE INDEX person_city ON person (city)");
    engine.execute("CREATE TABLE u (a INT UNIQUE)");
    engine.close();

    engine = Engine.open(dir.resolve("test.tbdb"));

    assertThat(query("SELECT name FROM person ORDER BY id").get(4)).containsExactly("Ed");
    engine.execute("INSERT INTO u VALUES (1)");
    assertThatThrownBy(() -> engine.execute("INSERT INTO u VALUES (1)"))
        .isInstanceOf(ConstraintViolationException.class);
    assertThatThrownBy(() -> engine.execute("CREATE INDEX person_city ON person (city)"))
        .isInstanceOf(SqlBindException.class);
    engine.verifyIntegrity();
  }

  @Test
  void largeTextValuesUseOverflowPages() {
    engine.execute("CREATE TABLE doc (id INT PRIMARY KEY, body TEXT)");
    String body = "ünïcödé ".repeat(2000);
    engine.execute("INSERT INTO doc VALUES (1, ?)", body);

    assertThat(query("SELECT body FROM doc")).containsExactly(List.of(body));
    engine.verifyIntegrity();
  }

  @Test
  void overlongIndexKeysAreRejectedWithoutDamage() {
    engine.execute("CREATE TABLE t (id INT PRIMARY KEY, s TEXT)");
    engine.execute("CREATE INDEX t_s ON t (s)");

    assertThatThrownBy(() -> engine.execute("INSERT INTO t VALUES (1, ?)", "x".repeat(600)))
        .isInstanceOf(SqlExecutionException.class)
        .hasMessageContaining("longer than the limit");
    assertThat(query("SELECT COUNT(*) FROM t")).containsExactly(List.of(0L));
    engine.verifyIntegrity();
  }

  @Test
  void orderByUsesExternalSortWhenMemoryIsSmall() {
    engine.close();
    engine = Engine.open(dir.resolve("sort.tbdb"), new Engine.Options(64, 2048));
    engine.execute("CREATE TABLE n (id INT PRIMARY KEY, v INT, s TEXT)");
    for (int i = 0; i < 400; i++) {
      engine.execute("INSERT INTO n VALUES (?, ?, ?)", i, (i * 7919) % 101, "row" + i);
    }

    List<List<Object>> sorted = query("SELECT v, id, s FROM n ORDER BY v DESC, id");

    assertThat(sorted).hasSize(400);
    for (int i = 1; i < sorted.size(); i++) {
      long prevV = (Long) sorted.get(i - 1).get(0);
      long v = (Long) sorted.get(i).get(0);
      assertThat(prevV).isGreaterThanOrEqualTo(v);
      if (prevV == v) {
        assertThat((Long) sorted.get(i - 1).get(1)).isLessThan((Long) sorted.get(i).get(1));
      }
    }
  }
}
