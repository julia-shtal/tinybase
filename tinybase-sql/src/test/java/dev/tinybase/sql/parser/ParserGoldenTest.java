package dev.tinybase.sql.parser;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tinybase.sql.ast.SqlFormatter;
import dev.tinybase.sql.ast.Statement;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Golden tests: every {@code golden/parser/*.sql} file is parsed as a script and printed back in
 * canonical form, one statement per line, and compared with the {@code .expected} file next to it.
 * Run with {@code -Dgolden.update=true} to rewrite the expected files, then review the diff.
 */
class ParserGoldenTest {

  static final Path DIR = Path.of("src/test/resources/golden/parser");

  @TestFactory
  Stream<DynamicTest> everyScriptPrintsAsExpected() throws IOException {
    List<Path> scripts;
    try (Stream<Path> files = Files.list(DIR)) {
      scripts = files.filter(p -> p.toString().endsWith(".sql")).sorted().toList();
    }
    assertThat(scripts).isNotEmpty();
    return scripts.stream()
        .map(
            script ->
                DynamicTest.dynamicTest(script.getFileName().toString(), () -> check(script)));
  }

  private static void check(Path script) throws IOException {
    String sql = Files.readString(script, StandardCharsets.UTF_8).replace("\r\n", "\n");
    List<Statement> statements = Parser.parseScript(sql);
    String actual =
        statements.stream().map(SqlFormatter::format).collect(Collectors.joining("\n")) + "\n";

    Path expectedFile = Path.of(script.toString().replaceAll("\\.sql$", ".expected"));
    if (Boolean.getBoolean("golden.update") || !Files.exists(expectedFile)) {
      Files.writeString(expectedFile, actual, StandardCharsets.UTF_8);
    }
    String expected = Files.readString(expectedFile, StandardCharsets.UTF_8).replace("\r\n", "\n");
    assertThat(actual).isEqualTo(expected);

    for (Statement statement : statements) {
      String printed = SqlFormatter.format(statement);
      assertThat(SqlFormatter.format(Parser.parse(printed)))
          .as("re-parsing %s", printed)
          .isEqualTo(printed);
    }
  }

  static void unchecked(IOException e) {
    throw new UncheckedIOException(e);
  }
}
