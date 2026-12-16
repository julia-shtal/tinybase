package dev.tinybase.sql.exec;

/** A statement failed while running, for example on a type error in a parameter. */
public class SqlExecutionException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public SqlExecutionException(String message) {
    super(message);
  }

  public SqlExecutionException(String message, Throwable cause) {
    super(message, cause);
  }
}
