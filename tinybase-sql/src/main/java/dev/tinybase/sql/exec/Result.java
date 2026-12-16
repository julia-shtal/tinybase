package dev.tinybase.sql.exec;

import java.util.List;

/**
 * The outcome of a statement. Queries fill {@code columns} and {@code rows}; other statements set
 * {@code affected} to the number of rows changed. Values are {@code Long}, {@code Double}, {@code
 * String}, {@code Boolean} or null.
 */
public record Result(List<String> columns, List<Object[]> rows, long affected) {

  public Result {
    columns = List.copyOf(columns);
    rows = List.copyOf(rows);
  }

  static Result ofRows(List<String> columns, List<Object[]> rows) {
    return new Result(columns, rows, rows.size());
  }

  static Result ofCount(long affected) {
    return new Result(List.of(), List.of(), affected);
  }
}
