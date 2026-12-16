package dev.tinybase.sql;

/** The text is not valid SQL of the supported dialect. */
public final class SqlSyntaxException extends SqlException {

  private static final long serialVersionUID = 1L;

  public SqlSyntaxException(String detail, Position position) {
    super(detail, position);
  }
}
