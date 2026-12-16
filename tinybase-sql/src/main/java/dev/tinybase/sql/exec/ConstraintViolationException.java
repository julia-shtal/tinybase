package dev.tinybase.sql.exec;

/** A statement would break a PRIMARY KEY, UNIQUE or NOT NULL constraint and was undone. */
public final class ConstraintViolationException extends SqlExecutionException {

  private static final long serialVersionUID = 1L;

  public ConstraintViolationException(String message) {
    super(message);
  }
}
