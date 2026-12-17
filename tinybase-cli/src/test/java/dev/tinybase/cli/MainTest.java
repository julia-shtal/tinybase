package dev.tinybase.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

  @TempDir Path dir;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  private int run(String stdin, String... args) throws IOException {
    return Main.run(
        args,
        new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  private String file() {
    return dir.resolve("main.tbdb").toString();
  }

  @Test
  void readsAScriptFromStandardInputAndKeepsTheData() throws IOException {
    int status =
        run("CREATE TABLE t (a INT, b TEXT);\nINSERT INTO t VALUES (1, 'é');\n.quit\n", file());
    assertThat(status).isZero();
    out.reset();
    assertThat(run("SELECT b FROM t", file())).isZero();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("é").contains("(1 row)");
  }

  @Test
  void commandOptionRunsStatementsWithoutSemicolons() throws IOException {
    assertThat(run("", file(), "-c", "CREATE TABLE t (a INT)", "-c", "INSERT INTO t VALUES (3)"))
        .isZero();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("OK").contains("1 row affected");
  }

  @Test
  void exitStatusIsOneWhenAStatementFails() throws IOException {
    assertThat(run("SELECT * FROM nothing;\n", file())).isEqualTo(1);
    assertThat(err.toString(StandardCharsets.UTF_8)).contains("Error: ");
  }

  @Test
  void badArgumentsPrintUsage() throws IOException {
    assertThat(run("")).isEqualTo(2);
    assertThat(run("", file(), "-x")).isEqualTo(2);
    assertThat(run("", file(), "-c")).isEqualTo(2);
    assertThat(err.toString(StandardCharsets.UTF_8)).contains("usage: tinybase");
  }

  @Test
  void unopenableFileIsReportedNotThrown() throws IOException {
    assertThat(run("", dir.toString())).isEqualTo(1);
    assertThat(err.toString(StandardCharsets.UTF_8)).contains("Error: ");
  }
}
