package dev.tinybase.sql.catalog;

import java.util.List;

/** A secondary index on {@code table}; {@code columns} are column ordinals of that table. */
public record IndexSchema(String name, String table, List<Integer> columns, boolean unique) {

  public IndexSchema {
    columns = List.copyOf(columns);
  }
}
