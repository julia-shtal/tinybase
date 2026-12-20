package dev.tinybase.pg;

import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.exec.Result;

/**
 * The text of CommandComplete that tells a client what a statement did, such as {@code SELECT 3}.
 */
final class CommandTags {

  private CommandTags() {}

  static String of(Statement statement, Result result) {
    return switch (statement) {
      case Statement.Select s -> "SELECT " + result.rows().size();
      case Statement.Insert s -> "INSERT 0 " + result.affected();
      case Statement.Update s -> "UPDATE " + result.affected();
      case Statement.Delete s -> "DELETE " + result.affected();
      case Statement.CreateTable s -> "CREATE TABLE";
      case Statement.CreateIndex s -> "CREATE INDEX";
      case Statement.DropTable s -> "DROP TABLE";
      case Statement.DropIndex s -> "DROP INDEX";
      case Statement.Explain s -> "EXPLAIN";
      case Statement.Analyze s -> "ANALYZE";
      case Statement.Transaction s ->
          s.action() == Statement.TransactionAction.BEGIN_READ_ONLY ? "BEGIN" : s.action().name();
    };
  }
}
