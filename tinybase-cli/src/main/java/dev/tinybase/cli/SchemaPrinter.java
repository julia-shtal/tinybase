package dev.tinybase.cli;

import static dev.tinybase.sql.ast.SqlFormatter.name;

import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.TableSchema;
import java.util.List;
import java.util.stream.Collectors;

/** Writes table and index definitions back as the SQL that creates them. */
final class SchemaPrinter {

  private SchemaPrinter() {}

  static String table(TableSchema table) {
    StringBuilder sql = new StringBuilder("CREATE TABLE " + name(table.name()) + " (");
    String separator = "\n  ";
    for (var column : table.columns()) {
      sql.append(separator).append(name(column.name())).append(' ').append(column.type());
      if (column.notNull()) {
        sql.append(" NOT NULL");
      }
      separator = ",\n  ";
    }
    if (!table.primaryKey().isEmpty()) {
      sql.append(separator).append("PRIMARY KEY ").append(columns(table, table.primaryKey()));
    }
    for (List<Integer> unique : table.uniques()) {
      sql.append(separator).append("UNIQUE ").append(columns(table, unique));
    }
    return sql.append("\n);").toString();
  }

  static String index(IndexSchema index, TableSchema table) {
    return "CREATE "
        + (index.unique() ? "UNIQUE " : "")
        + "INDEX "
        + name(index.name())
        + " ON "
        + name(table.name())
        + " "
        + columns(table, index.columns())
        + ";";
  }

  private static String columns(TableSchema table, List<Integer> ordinals) {
    return ordinals.stream()
        .map(i -> name(table.columns().get(i).name()))
        .collect(Collectors.joining(", ", "(", ")"));
  }
}
