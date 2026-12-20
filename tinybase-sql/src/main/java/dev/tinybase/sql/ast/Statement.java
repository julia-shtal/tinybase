package dev.tinybase.sql.ast;

import dev.tinybase.sql.Position;
import java.util.List;

/** A parsed SQL statement. Names are not checked against a catalog until binding. */
public sealed interface Statement {

  enum JoinKind {
    INNER,
    LEFT
  }

  enum TransactionAction {
    BEGIN,
    BEGIN_READ_ONLY,
    COMMIT,
    ROLLBACK
  }

  enum ConstraintKind {
    PRIMARY_KEY,
    UNIQUE
  }

  /** One entry of the select list: {@code *}, {@code t.*} or an expression with an alias. */
  sealed interface SelectItem {}

  record Star(Position position, Ident table) implements SelectItem {}

  record Projection(Expr expr, Ident alias) implements SelectItem {}

  record TableRef(Ident name, Ident alias) {}

  record Join(JoinKind kind, TableRef table, Expr on) {}

  record OrderItem(Expr expr, boolean descending) {}

  record Assignment(Ident column, Expr value) {}

  /** A column definition; the flags record which constraints were written on it. */
  record ColumnDef(Ident name, Ident type, boolean primaryKey, boolean notNull, boolean unique) {}

  record TableConstraint(Position position, ConstraintKind kind, List<Ident> columns) {
    public TableConstraint {
      columns = List.copyOf(columns);
    }
  }

  /**
   * {@code from} is null for a select without FROM; {@code limit} and {@code offset} may be null.
   */
  record Select(
      boolean distinct,
      List<SelectItem> items,
      TableRef from,
      List<Join> joins,
      Expr where,
      List<Expr> groupBy,
      Expr having,
      List<OrderItem> orderBy,
      Expr limit,
      Expr offset)
      implements Statement {
    public Select {
      items = List.copyOf(items);
      joins = List.copyOf(joins);
      groupBy = List.copyOf(groupBy);
      orderBy = List.copyOf(orderBy);
    }
  }

  /** {@code columns} is empty when the statement does not list them. */
  record Insert(Ident table, List<Ident> columns, List<List<Expr>> rows) implements Statement {
    public Insert {
      columns = List.copyOf(columns);
      rows = List.copyOf(rows.stream().map(List::copyOf).toList());
    }
  }

  record Update(Ident table, List<Assignment> assignments, Expr where) implements Statement {
    public Update {
      assignments = List.copyOf(assignments);
    }
  }

  record Delete(Ident table, Expr where) implements Statement {}

  record CreateTable(
      Ident name, boolean ifNotExists, List<ColumnDef> columns, List<TableConstraint> constraints)
      implements Statement {
    public CreateTable {
      columns = List.copyOf(columns);
      constraints = List.copyOf(constraints);
    }
  }

  record CreateIndex(
      Ident name, boolean unique, boolean ifNotExists, Ident table, List<Ident> columns)
      implements Statement {
    public CreateIndex {
      columns = List.copyOf(columns);
    }
  }

  record DropTable(Ident name, boolean ifExists) implements Statement {}

  record DropIndex(Ident name, boolean ifExists) implements Statement {}

  record Transaction(TransactionAction action) implements Statement {}

  record Explain(Statement statement) implements Statement {}

  /** {@code table} is null to analyze every table. */
  record Analyze(Ident table) implements Statement {}
}
