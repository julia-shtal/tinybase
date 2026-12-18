package dev.tinybase.sql.exec;

import dev.tinybase.sql.bind.BoundExpr;
import dev.tinybase.sql.bind.BoundStatement;
import dev.tinybase.sql.catalog.Column;
import dev.tinybase.sql.exec.ExprCompiler.Eval;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * INSERT, UPDATE and DELETE. Each statement logs its tree changes to an {@link Undo} and takes them
 * back if it fails, so a statement either applies completely or not at all. UPDATE and DELETE first
 * collect the matching rows and only then change the tree, so a statement never sees its own
 * writes.
 */
final class Dml {

  private final PersistentCatalog catalog;
  private final Object[] params;

  Dml(PersistentCatalog catalog, Object[] params) {
    this.catalog = catalog;
    this.params = params;
  }

  long insert(BoundStatement.Insert insert) {
    TableInfo table = catalog.tableInfo(insert.table().name());
    ExprCompiler compiler = new ExprCompiler(new int[0], Map.of(), params);
    List<Object[]> rows = new ArrayList<>();
    for (List<BoundExpr> values : insert.rows()) {
      Object[] row = new Object[table.types.size()];
      for (int i = 0; i < values.size(); i++) {
        int column = insert.columns().get(i);
        row[column] = compiler.compile(values.get(i)).eval(new Object[0]);
      }
      rows.add(checked(table, row));
    }
    return apply(
        undo -> {
          for (Object[] row : rows) {
            table.insert(table.keyFor(row), row, undo);
          }
        },
        rows.size());
  }

  long update(BoundStatement.Update update) {
    TableInfo table = catalog.tableInfo(update.table().name());
    ExprCompiler compiler = new ExprCompiler(new int[] {0}, Map.of(), params);
    List<Eval> values =
        update.assignments().stream().map(a -> compiler.compile(a.value())).toList();
    List<Match> matches = match(table, update.where());
    List<Object[]> updated = new ArrayList<>();
    for (Match match : matches) {
      Object[] row = match.row().clone();
      for (int i = 0; i < values.size(); i++) {
        row[update.assignments().get(i).column()] = values.get(i).eval(match.row());
      }
      updated.add(checked(table, row));
    }
    return apply(
        undo -> {
          for (Match match : matches) {
            table.delete(match.key(), match.row(), undo);
          }
          for (int i = 0; i < matches.size(); i++) {
            Object[] row = updated.get(i);
            byte[] key = table.hasPrimaryKey() ? table.keyFor(row) : matches.get(i).key();
            table.insert(key, row, undo);
          }
        },
        matches.size());
  }

  long delete(BoundStatement.Delete delete) {
    TableInfo table = catalog.tableInfo(delete.table().name());
    List<Match> matches = match(table, delete.where());
    return apply(
        undo -> {
          for (Match match : matches) {
            table.delete(match.key(), match.row(), undo);
          }
        },
        matches.size());
  }

  private record Match(byte[] key, Object[] row) {}

  private List<Match> match(TableInfo table, BoundExpr where) {
    Eval predicate =
        where == null ? null : new ExprCompiler(new int[] {0}, Map.of(), params).compile(where);
    List<Match> matches = new ArrayList<>();
    Access.RowCursor cursor =
        Planner.accessFor(table, where, params)
            .prepare(new ExprCompiler(new int[] {0}, Map.of(), params))
            .open(new Object[0]);
    Object[] row;
    while ((row = cursor.next()) != null) {
      if (predicate == null || Boolean.TRUE.equals(predicate.eval(row))) {
        matches.add(new Match(cursor.key(), row));
      }
    }
    return matches;
  }

  /** Converts values to the column types and enforces NOT NULL, including primary key columns. */
  private static Object[] checked(TableInfo table, Object[] row) {
    Set<Integer> key = new HashSet<>(table.schema.primaryKey());
    for (int i = 0; i < row.length; i++) {
      Column column = table.schema.columns().get(i);
      row[i] = Values.coerce(row[i], column.type());
      if (row[i] == null && (column.notNull() || key.contains(i))) {
        throw new ConstraintViolationException(
            "column '" + column.name() + "' of table '" + table.schema.name() + "' is NOT NULL");
      }
    }
    return row;
  }

  private interface Change {
    void run(Undo undo);
  }

  private static long apply(Change change, long affected) {
    Undo undo = new Undo();
    try {
      change.run(undo);
    } catch (RuntimeException | Error e) {
      undo.rollback();
      throw e;
    }
    return affected;
  }
}
