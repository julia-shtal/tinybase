package dev.tinybase.sql.parser;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.ast.SqlFormatter;
import dev.tinybase.sql.ast.Statement;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.StringLength;
import org.junit.jupiter.api.Test;

/**
 * The parser must accept or reject any input with {@link SqlSyntaxException} and nothing else, and
 * whatever it accepts must print and re-parse to the same text.
 */
class ParserFuzzTest {

  private static final String[] WORDS = {
    "SELECT",
    "FROM",
    "WHERE",
    "GROUP",
    "BY",
    "HAVING",
    "ORDER",
    "LIMIT",
    "OFFSET",
    "JOIN",
    "LEFT",
    "ON",
    "AND",
    "OR",
    "NOT",
    "IN",
    "LIKE",
    "BETWEEN",
    "IS",
    "NULL",
    "AS",
    "DISTINCT",
    "INSERT",
    "INTO",
    "VALUES",
    "UPDATE",
    "SET",
    "DELETE",
    "CREATE",
    "TABLE",
    "INDEX",
    "UNIQUE",
    "PRIMARY",
    "KEY",
    "DROP",
    "IF",
    "EXISTS",
    "EXPLAIN",
    "BEGIN",
    "COMMIT",
    "a",
    "b",
    "t",
    "count",
    "(",
    ")",
    ",",
    ";",
    ".",
    "*",
    "+",
    "-",
    "/",
    "%",
    "=",
    "<>",
    "<",
    ">=",
    "?",
    "1",
    "2.5",
    "'x'",
    "\"q\"",
    "--",
    "/*",
    "*/",
    "''",
    "'"
  };

  @Property(tries = 2_000)
  void arbitraryTextNeverFailsWithAnythingButASyntaxError(
      @ForAll @StringLength(max = 60) String text) {
    parseWithoutSurprises(text);
  }

  @Property(tries = 3_000)
  void randomTokenSequencesNeverFailWithAnythingButASyntaxError(@ForAll long seed) {
    Random random = new Random(seed);
    StringBuilder sql = new StringBuilder();
    for (int i = random.nextInt(25); i >= 0; i--) {
      sql.append(WORDS[random.nextInt(WORDS.length)]).append(random.nextBoolean() ? " " : "");
    }
    parseWithoutSurprises(sql.toString());
  }

  @Test
  void mutatedValidStatementsNeverFailWithAnythingButASyntaxError() throws IOException {
    List<String> statements = new ArrayList<>();
    try (Stream<Path> files = Files.list(ParserGoldenTest.DIR)) {
      for (Path script : files.filter(p -> p.toString().endsWith(".sql")).toList()) {
        String sql = Files.readString(script, StandardCharsets.UTF_8);
        Parser.parseScript(sql).forEach(s -> statements.add(SqlFormatter.format(s)));
      }
    }
    Random random = new Random(42);
    int accepted = 0;
    for (String statement : statements) {
      for (int round = 0; round < 300; round++) {
        accepted += parseWithoutSurprises(mutate(statement, random)) ? 1 : 0;
      }
    }

    assertThat(statements).hasSizeGreaterThan(50);
    assertThat(accepted).isPositive();
  }

  @Test
  void everyPrefixOfAValidStatementIsAcceptedOrRejectedCleanly() throws IOException {
    String sql =
        Files.readString(ParserGoldenTest.DIR.resolve("select.sql"), StandardCharsets.UTF_8);
    for (int end = 0; end <= sql.length(); end++) {
      parseWithoutSurprises(sql.substring(0, end));
    }
  }

  /**
   * @return whether the text parsed
   */
  private static boolean parseWithoutSurprises(String text) {
    List<Statement> statements;
    try {
      statements = Parser.parseScript(text);
    } catch (SqlSyntaxException expected) {
      assertThat(expected.position().line()).isPositive();
      assertThat(expected.position().column()).isPositive();
      return false;
    }
    for (Statement statement : statements) {
      String printed = SqlFormatter.format(statement);
      assertThat(SqlFormatter.format(Parser.parse(printed))).isEqualTo(printed);
    }
    return true;
  }

  private static String mutate(String sql, Random random) {
    StringBuilder mutated = new StringBuilder(sql);
    for (int edits = 1 + random.nextInt(3); edits > 0 && mutated.length() > 0; edits--) {
      int at = random.nextInt(mutated.length());
      switch (random.nextInt(4)) {
        case 0 -> mutated.deleteCharAt(at);
        case 1 -> mutated.insert(at, " " + WORDS[random.nextInt(WORDS.length)] + " ");
        case 2 -> mutated.setCharAt(at, (char) (32 + random.nextInt(95)));
        default -> mutated.setLength(at);
      }
    }
    return mutated.toString();
  }
}
