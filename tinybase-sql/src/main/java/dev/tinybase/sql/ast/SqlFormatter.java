package dev.tinybase.sql.ast;

import dev.tinybase.sql.ast.Statement.Analyze;
import dev.tinybase.sql.ast.Statement.Assignment;
import dev.tinybase.sql.ast.Statement.ColumnDef;
import dev.tinybase.sql.ast.Statement.ConstraintKind;
import dev.tinybase.sql.ast.Statement.CreateIndex;
import dev.tinybase.sql.ast.Statement.CreateTable;
import dev.tinybase.sql.ast.Statement.Delete;
import dev.tinybase.sql.ast.Statement.DropIndex;
import dev.tinybase.sql.ast.Statement.DropTable;
import dev.tinybase.sql.ast.Statement.Explain;
import dev.tinybase.sql.ast.Statement.Insert;
import dev.tinybase.sql.ast.Statement.Join;
import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.ast.Statement.OrderItem;
import dev.tinybase.sql.ast.Statement.Projection;
import dev.tinybase.sql.ast.Statement.Select;
import dev.tinybase.sql.ast.Statement.SelectItem;
import dev.tinybase.sql.ast.Statement.Star;
import dev.tinybase.sql.ast.Statement.TableRef;
import dev.tinybase.sql.ast.Statement.Transaction;
import dev.tinybase.sql.ast.Statement.Update;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Prints a statement as canonical SQL: keywords in upper case, names in lower case, one line, and
 * every operator application in parentheses so that precedence is visible. Parsing the output gives
 * back the same tree, which the tests rely on.
 */
public final class SqlFormatter {

  private SqlFormatter() {}

  public static String format(Statement statement) {
    return switch (statement) {
      case Select s -> select(s);
      case Insert i -> insert(i);
      case Update u -> update(u);
      case Delete d -> "DELETE FROM " + name(d.table()) + where(d.where());
      case CreateTable c -> createTable(c);
      case CreateIndex c -> createIndex(c);
      case DropTable d -> "DROP TABLE " + (d.ifExists() ? "IF EXISTS " : "") + name(d.name());
      case DropIndex d -> "DROP INDEX " + (d.ifExists() ? "IF EXISTS " : "") + name(d.name());
      case Transaction t -> t.action().name().replace('_', ' ');
      case Explain e -> "EXPLAIN " + format(e.statement());
      case Analyze a -> a.table() == null ? "ANALYZE" : "ANALYZE " + name(a.table());
    };
  }

  public static String format(Expr expr) {
    return switch (expr) {
      case Expr.IntLiteral e -> Long.toString(e.value());
      case Expr.DoubleLiteral e -> Double.toString(e.value());
      case Expr.StringLiteral e -> "'" + e.value().replace("'", "''") + "'";
      case Expr.BoolLiteral e -> e.value() ? "TRUE" : "FALSE";
      case Expr.NullLiteral e -> "NULL";
      case Expr.Parameter e -> "?";
      case Expr.ColumnRef e -> (e.table() == null ? "" : name(e.table()) + ".") + name(e.column());
      case Expr.Unary e -> "(" + e.op().symbol() + " " + format(e.operand()) + ")";
      case Expr.Binary e ->
          "(" + format(e.left()) + " " + e.op().symbol() + " " + format(e.right()) + ")";
      case Expr.Like e ->
          "("
              + format(e.value())
              + (e.negated() ? " NOT" : "")
              + " LIKE "
              + format(e.pattern())
              + ")";
      case Expr.InList e ->
          "(" + format(e.value()) + (e.negated() ? " NOT" : "") + " IN (" + list(e.items()) + "))";
      case Expr.Between e ->
          "("
              + format(e.value())
              + (e.negated() ? " NOT" : "")
              + " BETWEEN "
              + format(e.low())
              + " AND "
              + format(e.high())
              + ")";
      case Expr.IsNull e ->
          "(" + format(e.value()) + " IS" + (e.negated() ? " NOT" : "") + " NULL)";
      case Expr.Call e ->
          name(e.name())
              + "("
              + (e.star() ? "*" : (e.distinct() ? "DISTINCT " : "") + list(e.args()))
              + ")";
    };
  }

  private static String select(Select s) {
    StringBuilder sql = new StringBuilder("SELECT ");
    if (s.distinct()) {
      sql.append("DISTINCT ");
    }
    sql.append(join(s.items(), SqlFormatter::item));
    if (s.from() != null) {
      sql.append(" FROM ").append(table(s.from()));
    }
    for (Join join : s.joins()) {
      sql.append(join.kind() == JoinKind.LEFT ? " LEFT JOIN " : " INNER JOIN ")
          .append(table(join.table()))
          .append(" ON ")
          .append(format(join.on()));
    }
    sql.append(where(s.where()));
    if (!s.groupBy().isEmpty()) {
      sql.append(" GROUP BY ").append(list(s.groupBy()));
    }
    if (s.having() != null) {
      sql.append(" HAVING ").append(format(s.having()));
    }
    if (!s.orderBy().isEmpty()) {
      sql.append(" ORDER BY ").append(join(s.orderBy(), SqlFormatter::order));
    }
    if (s.limit() != null) {
      sql.append(" LIMIT ").append(format(s.limit()));
    }
    if (s.offset() != null) {
      sql.append(" OFFSET ").append(format(s.offset()));
    }
    return sql.toString();
  }

  private static String item(SelectItem item) {
    return switch (item) {
      case Star s -> s.table() == null ? "*" : name(s.table()) + ".*";
      case Projection p -> format(p.expr()) + (p.alias() == null ? "" : " AS " + name(p.alias()));
    };
  }

  private static String order(OrderItem item) {
    return format(item.expr()) + (item.descending() ? " DESC" : "");
  }

  private static String table(TableRef ref) {
    return name(ref.name()) + (ref.alias() == null ? "" : " AS " + name(ref.alias()));
  }

  private static String insert(Insert i) {
    String columns = i.columns().isEmpty() ? "" : " (" + names(i.columns()) + ")";
    return "INSERT INTO "
        + name(i.table())
        + columns
        + " VALUES "
        + join(i.rows(), row -> "(" + list(row) + ")");
  }

  private static String update(Update u) {
    return "UPDATE "
        + name(u.table())
        + " SET "
        + join(u.assignments(), SqlFormatter::assignment)
        + where(u.where());
  }

  private static String assignment(Assignment a) {
    return name(a.column()) + " = " + format(a.value());
  }

  private static String createTable(CreateTable c) {
    List<String> parts = new ArrayList<>();
    for (ColumnDef column : c.columns()) {
      parts.add(
          name(column.name())
              + " "
              + name(column.type())
              + (column.primaryKey() ? " PRIMARY KEY" : "")
              + (column.notNull() ? " NOT NULL" : "")
              + (column.unique() ? " UNIQUE" : ""));
    }
    for (Statement.TableConstraint constraint : c.constraints()) {
      parts.add(
          (constraint.kind() == ConstraintKind.PRIMARY_KEY ? "PRIMARY KEY (" : "UNIQUE (")
              + names(constraint.columns())
              + ")");
    }
    return "CREATE TABLE "
        + (c.ifNotExists() ? "IF NOT EXISTS " : "")
        + name(c.name())
        + " ("
        + String.join(", ", parts)
        + ")";
  }

  private static String createIndex(CreateIndex c) {
    return "CREATE "
        + (c.unique() ? "UNIQUE " : "")
        + "INDEX "
        + (c.ifNotExists() ? "IF NOT EXISTS " : "")
        + name(c.name())
        + " ON "
        + name(c.table())
        + " ("
        + names(c.columns())
        + ")";
  }

  private static String where(Expr where) {
    return where == null ? "" : " WHERE " + format(where);
  }

  private static String list(List<Expr> exprs) {
    return join(exprs, SqlFormatter::format);
  }

  private static String names(List<Ident> idents) {
    return join(idents, SqlFormatter::name);
  }

  private static <T> String join(List<T> items, Function<T, String> format) {
    return items.stream().map(format).collect(Collectors.joining(", "));
  }

  /** A name as it must be written to be read back: quoted unless it is a plain word. */
  public static String name(Ident ident) {
    return name(ident.name());
  }

  public static String name(String name) {
    boolean plain = name.matches("[a-z_][a-z0-9_]*") && !Keywords.isKeyword(name);
    return plain ? name : "\"" + name.replace("\"", "\"\"") + "\"";
  }
}
