package dev.tinybase.sql.catalog;

import java.util.Locale;
import java.util.Optional;

/** Column and expression types. {@code UNKNOWN} is the type of NULL and of parameters. */
public enum SqlType {
  INT,
  DOUBLE,
  TEXT,
  BOOL,
  UNKNOWN;

  public boolean isNumeric() {
    return this == INT || this == DOUBLE;
  }

  /** Whether a value of this type can be stored in a column of type {@code target}. */
  public boolean assignableTo(SqlType target) {
    return this == UNKNOWN || this == target || (this == INT && target == DOUBLE);
  }

  /** Maps the type names accepted in CREATE TABLE, case-insensitively. */
  public static Optional<SqlType> fromName(String name) {
    return switch (name.toLowerCase(Locale.ROOT)) {
      case "int", "integer", "bigint" -> Optional.of(INT);
      case "double", "real", "float" -> Optional.of(DOUBLE);
      case "text", "varchar", "string" -> Optional.of(TEXT);
      case "bool", "boolean" -> Optional.of(BOOL);
      default -> Optional.empty();
    };
  }
}
