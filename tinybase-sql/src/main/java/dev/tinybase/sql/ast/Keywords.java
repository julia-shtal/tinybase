package dev.tinybase.sql.ast;

import java.util.Locale;
import java.util.Set;

/** Words that cannot be used as bare names; quote them with double quotes to use them anyway. */
public final class Keywords {

  private static final Set<String> ALL =
      Set.of(
          "ANALYZE",
          "AND",
          "AS",
          "ASC",
          "BEGIN",
          "BETWEEN",
          "BY",
          "COMMIT",
          "CREATE",
          "DELETE",
          "DESC",
          "DISTINCT",
          "DROP",
          "EXISTS",
          "EXPLAIN",
          "FALSE",
          "FROM",
          "GROUP",
          "HAVING",
          "IF",
          "IN",
          "INDEX",
          "INNER",
          "INSERT",
          "INTO",
          "IS",
          "JOIN",
          "KEY",
          "LEFT",
          "LIKE",
          "LIMIT",
          "NOT",
          "NULL",
          "OFFSET",
          "ON",
          "OR",
          "ORDER",
          "OUTER",
          "PRIMARY",
          "ROLLBACK",
          "SELECT",
          "SET",
          "TABLE",
          "TRUE",
          "UNIQUE",
          "UPDATE",
          "VALUES",
          "WHERE");

  private Keywords() {}

  /** Whether {@code word}, in any case, is a keyword. */
  public static boolean isKeyword(String word) {
    return ALL.contains(word.toUpperCase(Locale.ROOT));
  }
}
