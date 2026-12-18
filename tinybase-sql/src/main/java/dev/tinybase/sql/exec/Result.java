package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.SqlType;
import java.util.List;

/**
 * The outcome of a statement. Queries fill {@code columns}, {@code types} (one per column) and
 * {@code rows}; other statements set {@code affected} to the number of rows changed. Values are
 * {@code Long}, {@code Double}, {@code String}, {@code Boolean} or null.
 */
public record Result(
    List<String> columns, List<SqlType> types, List<Object[]> rows, long affected) {

  public Result {
    columns = List.copyOf(columns);
    types = List.copyOf(types);
    rows = List.copyOf(rows);
    if (types.size() != columns.size()) {
      throw new IllegalArgumentException("one type per column is required");
    }
  }

  static Result ofRows(List<String> columns, List<SqlType> types, List<Object[]> rows) {
    return new Result(columns, types, rows, rows.size());
  }

  static Result ofCount(long affected) {
    return new Result(List.of(), List.of(), List.of(), affected);
  }
}
