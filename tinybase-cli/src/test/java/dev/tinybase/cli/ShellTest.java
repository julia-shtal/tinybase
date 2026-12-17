package dev.tinybase.cli;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tinybase.api.Database;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShellTest {

  @TempDir Path dir;

  private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
  private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
  private Database db;
  private Shell shell;

  @BeforeEach
  void open() {
    db = Database.open(dir.resolve("shell.tbdb"));
    shell =
        new Shell(
            db,
            new PrintStream(outBytes, true, StandardCharsets.UTF_8),
            new PrintStream(errBytes, true, StandardCharsets.UTF_8));
  }

  @AfterEach
  void close() {
    db.close();
  }

  private String out() {
    return outBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
  }

  private String err() {
    return errBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
  }

  @Test
  void runsStatementsThatSpanLinesAndPrintsATable() {
    shell.feed("CREATE TABLE item (id INT PRIMARY KEY,");
    assertThat(shell.prompt()).isEqualTo(Shell.CONTINUATION);
    shell.feed("  name TEXT, price DOUBLE);");
    assertThat(shell.prompt()).isEqualTo(Shell.PROMPT);
    shell.feed("INSERT INTO item VALUES (1, 'pen', 1.5), (22, NULL, 10.0);");
    shell.feed("SELECT * FROM item ORDER BY id;");
    assertThat(out())
        .isEqualTo(
            """
            OK
            2 rows affected
            id | name | price
            ---+------+------
             1 | pen  |   1.5
            22 | NULL |  10.0
            (2 rows)
            """);
    assertThat(shell.failed()).isFalse();
  }

  @Test
  void severalStatementsOnOneLineAndSemicolonsInsideStringsAndComments() {
    shell.feed("CREATE TABLE t (s TEXT); -- not; a statement end");
    shell.feed("INSERT INTO t VALUES ('a;b'); /* ; */ SELECT s FROM t;");
    assertThat(out()).contains("1 row affected").contains("a;b").contains("(1 row)");
    assertThat(err()).isEmpty();
  }

  @Test
  void errorsGoToStandardErrorAndTheShellContinues() {
    shell.feed("SELEC 1;");
    shell.feed("SELECT * FROM missing;");
    shell.feed("CREATE TABLE t (a INT);");
    assertThat(err()).contains("Error: ").hasLineCount(2);
    assertThat(out()).isEqualTo("OK\n");
    assertThat(shell.failed()).isTrue();
  }

  @Test
  void explainPrintsThePlanWithoutATable() {
    shell.feed("CREATE TABLE t (id INT PRIMARY KEY, v INT);");
    shell.feed("EXPLAIN SELECT * FROM t WHERE id = 5;");
    assertThat(out()).contains("IndexScan t using PRIMARY KEY (id = 5)").doesNotContain("---");
  }

  @Test
  void tablesAndSchemaShowDefinitions() {
    shell.feed("CREATE TABLE b (id INT PRIMARY KEY, name TEXT NOT NULL UNIQUE, \"order\" INT);");
    shell.feed("CREATE TABLE a (x BOOL);");
    shell.feed("CREATE INDEX b_order ON b (\"order\");");
    shell.feed(".tables");
    shell.feed(".schema b");
    assertThat(out())
        .endsWith(
            """
            a
            b
            CREATE TABLE b (
              id INT NOT NULL,
              name TEXT NOT NULL,
              "order" INT,
              PRIMARY KEY (id),
              UNIQUE (name)
            );
            CREATE INDEX b_order ON b ("order");
            """);
    outBytes.reset();
    shell.feed(".schema b_order");
    assertThat(out()).isEqualTo("CREATE INDEX b_order ON b (\"order\");\n");
    outBytes.reset();
    shell.feed(".schema");
    assertThat(out()).contains("CREATE TABLE a (").contains("CREATE TABLE b (");
    shell.feed(".schema nothing");
    assertThat(err()).contains("no such table or index: nothing");
  }

  @Test
  void schemaOutputCreatesTheSameSchemaWhenRunAgain() {
    shell.feed("CREATE TABLE t (a INT PRIMARY KEY, b TEXT NOT NULL UNIQUE, c DOUBLE);");
    shell.feed("CREATE UNIQUE INDEX t_c ON t (c, a);");
    shell.feed(".schema");
    String script = out().replace("OK\n", "");
    try (Database copy = Database.open(dir.resolve("copy.tbdb"))) {
      copy.executeScript(script);
      assertThat(copy.tables()).isEqualTo(db.tables());
      assertThat(copy.indexes()).isEqualTo(db.indexes());
    }
  }

  @Test
  void timerPrintsRunTimeUntilSwitchedOff() {
    shell.feed(".timer on");
    shell.feed("CREATE TABLE t (a INT);");
    assertThat(out()).matches("(?s)OK\\nTime: \\d+\\.\\d{3} ms\\n");
    outBytes.reset();
    shell.feed(".timer off");
    shell.feed("DROP TABLE t;");
    assertThat(out()).isEqualTo("OK\n");
    shell.feed(".timer maybe");
    assertThat(err()).contains("usage: .timer on|off");
  }

  @Test
  void quitStopsAndUnknownCommandsAreReported() {
    assertThat(shell.feed(".help")).isTrue();
    assertThat(out()).contains(".tables").contains(".timer");
    assertThat(shell.feed(".bogus")).isTrue();
    assertThat(err()).contains("unknown command .bogus");
    assertThat(shell.feed(".quit")).isFalse();
    assertThat(shell.feed(".exit")).isFalse();
  }

  @Test
  void dotCommandsAreNotRecognisedInsideAStatement() {
    shell.feed("SELECT 1");
    shell.feed(".tables");
    assertThat(shell.prompt()).isEqualTo(Shell.CONTINUATION);
    assertThat(out()).isEmpty();
    shell.feed(";");
    assertThat(err()).isNotEmpty();
  }

  @Test
  void cancelDropsHalfTypedInputAndFinishRunsAStatementWithoutSemicolon() {
    shell.feed("SELECT 1 +");
    shell.cancelInput();
    assertThat(shell.prompt()).isEqualTo(Shell.PROMPT);
    shell.feed("CREATE TABLE t (a INT)");
    shell.finish();
    assertThat(out()).isEqualTo("OK\n");
    shell.finish();
    assertThat(out()).isEqualTo("OK\n");
  }

  @Test
  void transactionsWorkAcrossLines() {
    shell.feed("CREATE TABLE t (a INT);");
    shell.feed("BEGIN;");
    shell.feed("INSERT INTO t VALUES (1);");
    shell.feed("ROLLBACK;");
    shell.feed("SELECT COUNT(*) FROM t;");
    assertThat(out()).contains(" 0").contains("(1 row)");
  }

  @Test
  void leadingCommentDoesNotHideTheKindOfStatement() {
    shell.feed("CREATE TABLE t (a INT);");
    shell.feed("-- add one\nINSERT INTO t VALUES (1);");
    assertThat(out()).endsWith("1 row affected\n");
  }
}
