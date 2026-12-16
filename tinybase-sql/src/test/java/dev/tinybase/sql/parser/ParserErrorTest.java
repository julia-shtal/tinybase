package dev.tinybase.sql.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.SqlSyntaxException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Error messages are part of the interface: they name line:column and what was expected. */
class ParserErrorTest {

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          SELECT FROM t                      | 1:8: expected expression but found 'FROM'
          SELECT a FROM                      | 1:14: expected table name but found end of input
          SELECT a FROM t WHERE              | 1:22: expected expression but found end of input
          SELECT a FROM t LIMIT              | 1:22: expected expression but found end of input
          SELECT a FROM t GROUP a            | 1:23: expected BY but found name 'a'
          SELECT * FROM a JOIN b             | 1:23: expected ON but found end of input
          SELECT a NOT b FROM t              | 1:14: expected LIKE, IN or BETWEEN after NOT but found name 'b'
          SELECT a IN ()                     | 1:14: expected expression but found ')'
          SELECT (SELECT 1)                  | 1:9: subqueries are not supported
          SELECT a IN (SELECT 1)             | 1:14: subqueries are not supported
          SELECT 1 SELECT 2                  | 1:10: expected end of statement but found 'SELECT'
          SELECT 1; SELECT 2                 | 1:11: expected end of input but found 'SELECT'
          SELECT 1 2                         | 1:10: expected end of statement but found '2'
          INSERT INTO t VALUES 1             | 1:22: expected '(' but found '1'
          INSERT INTO t VALUES (1            | 1:24: expected ',' or ')' but found end of input
          INSERT INTO t SELECT 1             | 1:15: expected VALUES but found 'SELECT'
          UPDATE t SET a 1                   | 1:16: expected '=' but found '1'
          DELETE t                           | 1:8: expected FROM but found name 't'
          CREATE FOO                         | 1:8: expected TABLE, INDEX or UNIQUE INDEX but found name 'foo'
          CREATE UNIQUE TABLE t (a INT)      | 1:15: expected INDEX but found 'TABLE'
          CREATE TABLE t (id INT PRIMARY)    | 1:31: expected KEY but found ')'
          CREATE TABLE t ()                  | 1:17: expected column name or constraint but found ')'
          CREATE TABLE t (a)                 | 1:18: expected column type but found ')'
          CREATE TABLE select (a INT)        | 1:14: expected table name but found keyword 'SELECT' (write it in double quotes to use it as a name)
          CREATE INDEX i ON t ()             | 1:22: expected column name but found ')'
          DROP VIEW v                        | 1:6: expected TABLE or INDEX but found name 'view'
          EXPLAIN BEGIN                      | 1:9: EXPLAIN supports SELECT, INSERT, UPDATE and DELETE only
          SELECT 'abc                        | 1:8: unterminated string, missing closing '
          SELECT "abc                        | 1:8: unterminated quoted name, missing closing "
          SELECT ""                          | 1:8: a quoted name cannot be empty
          SELECT 1 /* open                   | 1:10: unterminated comment, missing */
          SELECT a @ b                       | 1:10: unexpected character '@'
          SELECT a !b                        | 1:10: unexpected character '!' (did you mean '!='?)
          SELECT 12abc                       | 1:8: malformed number '12a'
          SELECT 1e999                       | 1:8: number '1e999' is out of range
          SELECT 9223372036854775808         | 1:8: integer 9223372036854775808 does not fit in 64 bits; write it with a decimal point
          SELECT -9223372036854775809        | 1:9: integer -9223372036854775809 does not fit in 64 bits; write it with a decimal point
          """)
  void errorsNameThePositionAndWhatWasExpected(String sql, String message) {
    assertThatThrownBy(() -> Parser.parse(sql.strip()))
        .isInstanceOf(SqlSyntaxException.class)
        .hasMessage(message.strip());
  }

  @Test
  void emptyInputAsksForAStatement() {
    assertThatThrownBy(() -> Parser.parse("   "))
        .isInstanceOf(SqlSyntaxException.class)
        .hasMessageStartingWith("1:4: expected a statement (SELECT, INSERT")
        .hasMessageEndingWith("but found end of input");
  }

  @Test
  void positionsCountLinesAndColumnsFromOne() {
    SqlSyntaxException error = catchSyntaxError("SELECT a\nFROM t\n\tWHERE a = ;");

    assertThat(error.position().line()).isEqualTo(3);
    assertThat(error.position().column()).isEqualTo(12);
    assertThat(error.detail()).isEqualTo("expected expression but found ';'");
    assertThat(error).hasMessage("3:12: expected expression but found ';'");
  }

  @Test
  void aBadStatementInAScriptIsReportedAtItsOwnPosition() {
    assertThatThrownBy(() -> Parser.parseScript("SELECT 1;\nSELECT 2;\nSELECT FROM t;"))
        .isInstanceOf(SqlSyntaxException.class)
        .hasMessage("3:8: expected expression but found 'FROM'");
  }

  @Test
  void anIdentifierThatIsAKeywordCanBeQuoted() {
    assertThat(Parser.parse("SELECT \"from\" FROM \"table\"")).isNotNull();
  }

  private static SqlSyntaxException catchSyntaxError(String sql) {
    try {
      Parser.parse(sql);
    } catch (SqlSyntaxException e) {
      return e;
    }
    throw new AssertionError("expected a syntax error for: " + sql);
  }
}
