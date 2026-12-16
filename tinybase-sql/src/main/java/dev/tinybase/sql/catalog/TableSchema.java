package dev.tinybase.sql.catalog;

import java.util.List;

/**
 * A table definition. {@code primaryKey} and each entry of {@code uniques} list column ordinals;
 * the primary key is empty for a table that uses a hidden row id.
 */
public record TableSchema(
    String name, List<Column> columns, List<Integer> primaryKey, List<List<Integer>> uniques) {

  public TableSchema {
    columns = List.copyOf(columns);
    primaryKey = List.copyOf(primaryKey);
    uniques = List.copyOf(uniques.stream().map(List::copyOf).toList());
  }

  /** Ordinal of the column called {@code columnName}, or -1. */
  public int columnIndex(String columnName) {
    for (int i = 0; i < columns.size(); i++) {
      if (columns.get(i).name().equals(columnName)) {
        return i;
      }
    }
    return -1;
  }
}
