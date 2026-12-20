package dev.tinybase.sql.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.ast.SqlFormatter;
import dev.tinybase.sql.ast.Statement.Transaction;
import dev.tinybase.sql.ast.Statement.TransactionAction;
import org.junit.jupiter.api.Test;

class TransactionParserTest {

  @Test
  void beginReadOnlyIsItsOwnAction() {
    assertThat(Parser.parse("BEGIN READ ONLY"))
        .isEqualTo(new Transaction(TransactionAction.BEGIN_READ_ONLY));
    assertThat(Parser.parse("begin transaction read only"))
        .isEqualTo(new Transaction(TransactionAction.BEGIN_READ_ONLY));
    assertThat(Parser.parse("BEGIN")).isEqualTo(new Transaction(TransactionAction.BEGIN));
  }

  @Test
  void theFormattedStatementParsesBack() {
    var statement = Parser.parse("BEGIN READ ONLY");
    assertThat(SqlFormatter.format(statement)).isEqualTo("BEGIN READ ONLY");
    assertThat(Parser.parse(SqlFormatter.format(statement))).isEqualTo(statement);
  }

  @Test
  void readMustBeFollowedByOnly() {
    assertThatThrownBy(() -> Parser.parse("BEGIN READ")).isInstanceOf(SqlSyntaxException.class);
    assertThatThrownBy(() -> Parser.parse("BEGIN READ WRITE"))
        .isInstanceOf(SqlSyntaxException.class);
  }
}
