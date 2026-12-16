package dev.tinybase.sql;

/** The statement parses but does not make sense: unknown names, type errors, bad grouping. */
public final class SqlBindException extends SqlException {

  private static final long serialVersionUID = 1L;

  public SqlBindException(String detail, Position position) {
    super(detail, position);
  }
}
