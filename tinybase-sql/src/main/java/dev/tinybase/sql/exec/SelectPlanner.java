package dev.tinybase.sql.exec;

import dev.tinybase.sql.bind.BoundExpr;
import dev.tinybase.sql.bind.BoundStatement.Join;
import dev.tinybase.sql.bind.BoundStatement.Order;
import dev.tinybase.sql.bind.BoundStatement.Output;
import dev.tinybase.sql.bind.BoundStatement.Select;
import dev.tinybase.sql.bind.BoundStatement.Source;
import dev.tinybase.sql.exec.ExprCompiler.Eval;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the operator tree of a SELECT in a fixed order, without choosing between alternatives
 * (that is the job of the cost-based planner):
 *
 * <pre>
 * Scan/Join -> Filter(where) -> Aggregate -> Filter(having) -> Project -> Distinct -> Sort -> Limit
 * </pre>
 *
 * Project computes the select list followed by the ORDER BY keys, so the sort sees both; {@link
 * Plan#width()} tells how many leading columns are the answer.
 */
final class SelectPlanner {

  /** A runnable plan: pull rows from {@code root} and keep the first {@code width} columns. */
  record Plan(Operator root, List<String> names, int width) {}

  private final PersistentCatalog catalog;
  private final Object[] params;
  private final long sortBudget;
  private final Path tempDir;

  SelectPlanner(PersistentCatalog catalog, Object[] params, long sortBudget, Path tempDir) {
    this.catalog = catalog;
    this.params = params;
    this.sortBudget = sortBudget;
    this.tempDir = tempDir;
  }

  Plan plan(Select select) {
    int[] offsets = new int[select.sources().size()];
    int width = 0;
    for (int i = 0; i < offsets.length; i++) {
      offsets[i] = width;
      width += select.sources().get(i).table().columns().size();
    }
    ExprCompiler base = new ExprCompiler(offsets, Map.of(), params);

    Operator root = from(select, base, offsets);
    if (select.where() != null) {
      root = new Operators.Filter(root, base.compile(select.where()));
    }

    ExprCompiler top = base;
    if (select.aggregated()) {
      Map<BoundExpr, Integer> slots = new HashMap<>();
      root = aggregate(select, base, root, slots);
      top = new ExprCompiler(offsets, slots, params);
      if (select.having() != null) {
        root = new Operators.Filter(root, top.compile(select.having()));
      }
    }

    List<Eval> columns = new ArrayList<>();
    List<String> names = new ArrayList<>();
    for (Output output : select.outputs()) {
      columns.add(top.compile(output.expr()));
      names.add(output.name());
    }
    int answerWidth = columns.size();
    List<SortOperator.Key> keys = new ArrayList<>();
    for (Order order : select.orderBy()) {
      keys.add(new SortOperator.Key(columns.size(), order.descending()));
      columns.add(top.compile(order.expr()));
    }
    root = new Operators.Project(root, columns);
    if (select.distinct()) {
      root = new Operators.Distinct(root, answerWidth);
    }
    if (!keys.isEmpty()) {
      root = new SortOperator(root, keys, sortBudget, tempDir);
    }
    if (select.limit() != null || select.offset() != null) {
      root =
          new Operators.Limit(
              root, constant(base, select.limit(), -1), constant(base, select.offset(), 0));
    }
    return new Plan(root, names, answerWidth);
  }

  private Operator from(Select select, ExprCompiler compiler, int[] offsets) {
    List<Source> sources = select.sources();
    if (sources.isEmpty()) {
      return new Operators.SingleRow();
    }
    Operator root = new Operators.Scan(catalog.tableInfo(sources.get(0).table().name()));
    for (Join join : select.joins()) {
      TableInfo right = catalog.tableInfo(sources.get(join.source()).table().name());
      root =
          new Operators.NestedLoopJoin(
              root,
              new Operators.Scan(right),
              join.kind(),
              compiler.compile(join.on()),
              right.schema.columns().size());
    }
    return root;
  }

  private Operator aggregate(
      Select select, ExprCompiler base, Operator input, Map<BoundExpr, Integer> slots) {
    Set<BoundExpr.Aggregate> aggregates = new LinkedHashSet<>();
    for (Output output : select.outputs()) {
      collect(output.expr(), aggregates);
    }
    collect(select.having(), aggregates);
    for (Order order : select.orderBy()) {
      collect(order.expr(), aggregates);
    }
    List<Eval> keys = new ArrayList<>();
    for (BoundExpr key : select.groupBy()) {
      slots.putIfAbsent(key, keys.size());
      keys.add(base.compile(key));
    }
    List<AggregateOperator.Spec> specs = new ArrayList<>();
    for (BoundExpr.Aggregate aggregate : aggregates) {
      slots.put(aggregate, keys.size() + specs.size());
      Eval argument = aggregate.arg() == null ? null : base.compile(aggregate.arg());
      specs.add(new AggregateOperator.Spec(aggregate.function(), argument, aggregate.distinct()));
    }
    return new AggregateOperator(input, keys, specs);
  }

  private static void collect(BoundExpr expr, Set<BoundExpr.Aggregate> found) {
    switch (expr) {
      case null -> {}
      case BoundExpr.Aggregate e -> found.add(e);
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
      case BoundExpr.Literal e -> {}
      case BoundExpr.Param e -> {}
      case BoundExpr.Column e -> {}
    }
  }

  /** Evaluates a LIMIT or OFFSET expression; NULL or a negative value gives {@code fallback}. */
  private static long constant(ExprCompiler compiler, BoundExpr expr, long fallback) {
    if (expr == null) {
      return fallback;
    }
    Object value = compiler.compile(expr).eval(new Object[0]);
    return value instanceof Long l && l >= 0 ? l : fallback;
  }
}
