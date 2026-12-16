package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.bind.BoundExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Helpers for taking bound expressions apart. */
final class Exprs {

  private Exprs() {}

  /** The conjuncts of {@code expr}: the operands of nested ANDs, or the expression itself. */
  static void conjuncts(BoundExpr expr, List<BoundExpr> out) {
    if (expr == null) {
      return;
    }
    if (expr instanceof BoundExpr.Binary b && b.op() == BinaryOp.AND) {
      conjuncts(b.left(), out);
      conjuncts(b.right(), out);
    } else {
      out.add(expr);
    }
  }

  static List<BoundExpr> conjuncts(BoundExpr expr) {
    List<BoundExpr> out = new ArrayList<>();
    conjuncts(expr, out);
    return out;
  }

  /** The indexes of the FROM sources whose columns {@code expr} reads. */
  static Set<Integer> sources(BoundExpr expr) {
    Set<Integer> found = new TreeSet<>();
    collect(expr, found);
    return found;
  }

  private static void collect(BoundExpr expr, Set<Integer> found) {
    switch (expr) {
      case null -> {}
      case BoundExpr.Column e -> found.add(e.source());
      case BoundExpr.Literal e -> {}
      case BoundExpr.Param e -> {}
      case BoundExpr.Unary e -> collect(e.operand(), found);
      case BoundExpr.Binary e -> {
        collect(e.left(), found);
        collect(e.right(), found);
      }
      case BoundExpr.Like e -> {
        collect(e.value(), found);
        collect(e.pattern(), found);
      }
      case BoundExpr.InList e -> {
        collect(e.value(), found);
        e.items().forEach(item -> collect(item, found));
      }
      case BoundExpr.Between e -> {
        collect(e.value(), found);
        collect(e.low(), found);
        collect(e.high(), found);
      }
      case BoundExpr.IsNull e -> collect(e.value(), found);
      case BoundExpr.Aggregate e -> collect(e.arg(), found);
    }
  }

  /** Adds every aggregate call inside {@code expr} to {@code found}, in order of appearance. */
  static void aggregates(BoundExpr expr, Set<BoundExpr.Aggregate> found) {
    switch (expr) {
      case null -> {}
      case BoundExpr.Aggregate e -> found.add(e);
      case BoundExpr.Unary e -> aggregates(e.operand(), found);
      case BoundExpr.Binary e -> {
        aggregates(e.left(), found);
        aggregates(e.right(), found);
      }
      case BoundExpr.Like e -> {
        aggregates(e.value(), found);
        aggregates(e.pattern(), found);
      }
      case BoundExpr.InList e -> {
        aggregates(e.value(), found);
        e.items().forEach(item -> aggregates(item, found));
      }
      case BoundExpr.Between e -> {
        aggregates(e.value(), found);
        aggregates(e.low(), found);
        aggregates(e.high(), found);
      }
      case BoundExpr.IsNull e -> aggregates(e.value(), found);
      case BoundExpr.Literal e -> {}
      case BoundExpr.Param e -> {}
      case BoundExpr.Column e -> {}
    }
  }

  /** Renders an expression for EXPLAIN; {@code names} are the FROM aliases, by source index. */
  static String text(BoundExpr expr, List<String> names) {
    return switch (expr) {
      case BoundExpr.Literal e ->
          e.value() == null
              ? "NULL"
              : e.value() instanceof String s
                  ? "'" + s.replace("'", "''") + "'"
                  : e.value().toString();
      case BoundExpr.Param e -> "?" + (e.index() + 1);
      case BoundExpr.Column e ->
          names.size() > 1 ? names.get(e.source()) + "." + e.name() : e.name();
      case BoundExpr.Unary e ->
          "("
              + e.op().symbol()
              + (e.op().symbol().length() > 1 ? " " : "")
              + text(e.operand(), names)
              + ")";
      case BoundExpr.Binary e ->
          "(" + text(e.left(), names) + " " + e.op().symbol() + " " + text(e.right(), names) + ")";
      case BoundExpr.Like e ->
          "("
              + text(e.value(), names)
              + (e.negated() ? " NOT LIKE " : " LIKE ")
              + text(e.pattern(), names)
              + ")";
      case BoundExpr.InList e ->
          "("
              + text(e.value(), names)
              + (e.negated() ? " NOT IN (" : " IN (")
              + String.join(", ", e.items().stream().map(i -> text(i, names)).toList())
              + "))";
      case BoundExpr.Between e ->
          "("
              + text(e.value(), names)
              + (e.negated() ? " NOT BETWEEN " : " BETWEEN ")
              + text(e.low(), names)
              + " AND "
              + text(e.high(), names)
              + ")";
      case BoundExpr.IsNull e ->
          "(" + text(e.value(), names) + (e.negated() ? " IS NOT NULL)" : " IS NULL)");
      case BoundExpr.Aggregate e ->
          e.function()
              + "("
              + (e.distinct() ? "DISTINCT " : "")
              + (e.arg() == null ? "*" : text(e.arg(), names))
              + ")";
    };
  }
}
