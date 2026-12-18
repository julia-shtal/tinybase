package dev.tinybase.pg;

import dev.tinybase.sql.SqlBindException;
import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.exec.ConstraintViolationException;
import dev.tinybase.sql.exec.SqlExecutionException;
import dev.tinybase.storage.StorageException;

/**
 * An error that is sent to the client as an ErrorResponse: a five character SQLSTATE and a message.
 * A {@code fatal} error ends the connection (a malformed message, where the position in the stream
 * is lost); any other error only fails the current statement.
 */
final class PgException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  static final String SYNTAX_ERROR = "42601";
  static final String PROTOCOL_VIOLATION = "08P01";
  static final String INVALID_TEXT = "22P02";
  static final String FEATURE_NOT_SUPPORTED = "0A000";

  private final String state;
  private final boolean fatal;

  PgException(String state, String message) {
    this(state, message, false);
  }

  PgException(String state, String message, boolean fatal) {
    super(message);
    this.state = state;
    this.fatal = fatal;
  }

  static PgException violation(String message) {
    return new PgException(PROTOCOL_VIOLATION, message, true);
  }

  String state() {
    return state;
  }

  boolean fatal() {
    return fatal;
  }

  /** The error a client should see for anything thrown while running a statement. */
  static PgException of(Throwable failure) {
    return switch (failure) {
      case PgException e -> e;
      case SqlSyntaxException e -> new PgException(SYNTAX_ERROR, e.getMessage());
      case SqlBindException e -> new PgException("42000", e.getMessage());
      case ConstraintViolationException e -> new PgException("23000", e.getMessage());
      case SqlExecutionException e -> new PgException("42000", e.getMessage());
      case StorageException e -> new PgException("58030", e.getMessage());
      default -> new PgException("XX000", "internal error: " + failure);
    };
  }
}
