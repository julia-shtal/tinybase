package dev.tinybase.jdbc;

import dev.tinybase.sql.SqlBindException;
import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.exec.ConstraintViolationException;
import dev.tinybase.sql.exec.SqlExecutionException;
import dev.tinybase.storage.StorageException;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLSyntaxErrorException;

/** Maps the exceptions of the engine to {@link SQLException}s with a standard SQLSTATE. */
final class Errors {

  static final String GENERAL = "HY000";
  static final String CLOSED = "08003";
  static final String CONNECT_FAILED = "08001";
  static final String BAD_VALUE = "22018";
  static final String OUT_OF_RANGE = "22003";
  static final String INVALID_STATE = "24000";

  private Errors() {}

  static SQLException of(RuntimeException e) {
    return switch (e) {
      case SqlSyntaxException s -> new SQLSyntaxErrorException(s.getMessage(), "42000", s);
      case SqlBindException b -> new SQLSyntaxErrorException(b.getMessage(), "42000", b);
      case ConstraintViolationException c ->
          new SQLIntegrityConstraintViolationException(c.getMessage(), "23000", c);
      case SqlExecutionException x -> new SQLException(x.getMessage(), GENERAL, x);
      case StorageException x -> new SQLException(x.getMessage(), "58030", x);
      default -> new SQLException(e.toString(), GENERAL, e);
    };
  }

  static SQLException closed(String what) {
    return new SQLException(what + " is closed", CLOSED);
  }
}
