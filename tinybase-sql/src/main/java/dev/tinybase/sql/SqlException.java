package dev.tinybase.sql;

/** An error in a SQL statement, reported with the position it was found at. */
public abstract class SqlException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final Position position;
  private final String detail;

  protected SqlException(String detail, Position position) {
    super(position + ": " + detail);
    this.position = position;
    this.detail = detail;
  }

  public Position position() {
    return position;
  }

  /** The message without the position prefix. */
  public String detail() {
    return detail;
  }
}
