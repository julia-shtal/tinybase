package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.bind.BoundExpr;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.exec.ExprCompiler.Eval;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A node of a physical plan: it knows its estimated output rows and cost (including its inputs),
 * can print itself for EXPLAIN, and can build the operator that runs it. Nodes are immutable;
 * expressions are compiled only when the operator is built, because only then are the parameter
 * values known.
 */
abstract class PlanNode {

  /** What building an operator needs from the execution. */
  record Env(Object[] params, long sortBudget, Path tempDir) {}

  final double rows;
  final double cost;

  PlanNode(double rows, double cost) {
    this.rows = rows;
    this.cost = cost;
  }

  abstract Operator build(Env env);

  /** The node without its estimates and inputs. */
  abstract String label();

  List<PlanNode> children() {
    return List.of();
  }

  /** The plan as an indented tree, one node per line. */
  final List<String> describe() {
    List<String> lines = new ArrayList<>();
    describe(lines, 0);
    return lines;
  }

  private void describe(List<String> lines, int depth) {
    lines.add(
        "  ".repeat(depth)
            + label()
            + String.format(Locale.ROOT, "  (rows=%.0f cost=%.1f)", rows, cost));
    for (PlanNode child : children()) {
      child.describe(lines, depth + 1);
    }
  }

  /** All conditions must be true; null if there are none. */
  static Eval all(ExprCompiler compiler, List<BoundExpr> conditions) {
    if (conditions.isEmpty()) {
      return null;
    }
    List<Eval> evals = conditions.stream().map(compiler::compile).toList();
    return row -> {
      for (Eval eval : evals) {
        if (!Boolean.TRUE.equals(eval.eval(row))) {
          return false;
        }
      }
      return true;
    };
  }

  static String text(List<BoundExpr> conditions, List<String> names) {
    return conditions.stream().map(c -> Exprs.text(c, names)).collect(Collectors.joining(" AND "));
  }

  // ---- leaves and joins ----

  static final class SingleRow extends PlanNode {
    SingleRow() {
      super(1, 0);
    }

    @Override
    Operator build(Env env) {
      return new Operators.SingleRow();
    }

    @Override
    String label() {
      return "SingleRow";
    }
  }

  /** Reads one table through an access path and applies the single-table conditions. */
  static final class Scan extends PlanNode {
    private final Access access;
    private final List<BoundExpr> filters;
    private final int[] offsets;
    private final List<String> names;

    Scan(
        Access access,
        List<BoundExpr> filters,
        int[] offsets,
        List<String> names,
        double rows,
        double cost) {
      super(rows, cost);
      this.access = access;
      this.filters = filters;
      this.offsets = offsets;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      ExprCompiler compiler = new ExprCompiler(offsets, Map.of(), env.params());
      Operator scan = new Operators.AccessScan(access.prepare(compiler));
      Eval filter = all(compiler, filters);
      return filter == null ? scan : new Operators.Filter(scan, filter);
    }

    @Override
    String label() {
      return access.describe(names) + (filters.isEmpty() ? "" : " filter " + text(filters, names));
    }
  }

  /** Joins by running the right input again for every left row. */
  static final class NestedLoop extends PlanNode {
    private final PlanNode left;
    private final PlanNode right;
    private final JoinKind kind;
    private final List<BoundExpr> conditions;
    private final int[] offsets;
    private final int rightWidth;
    private final List<String> names;

    NestedLoop(
        PlanNode left,
        PlanNode right,
        JoinKind kind,
        List<BoundExpr> conditions,
        int[] offsets,
        int rightWidth,
        List<String> names,
        double rows,
        double cost) {
      super(rows, cost);
      this.left = left;
      this.right = right;
      this.kind = kind;
      this.conditions = conditions;
      this.offsets = offsets;
      this.rightWidth = rightWidth;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      ExprCompiler compiler = new ExprCompiler(offsets, Map.of(), env.params());
      return new Operators.NestedLoopJoin(
          left.build(env), right.build(env), kind, all(compiler, conditions), rightWidth);
    }

    @Override
    String label() {
      return "NestedLoopJoin "
          + kind
          + (conditions.isEmpty() ? "" : " on " + text(conditions, names));
    }

    @Override
    List<PlanNode> children() {
      return List.of(left, right);
    }
  }

  /** Joins by looking the right table up in an index for every left row. */
  static final class IndexJoin extends PlanNode {
    private final PlanNode left;
    private final Access access;
    private final JoinKind kind;
    private final List<BoundExpr> conditions;
    private final int[] leftOffsets;
    private final int[] offsets;
    private final int rightWidth;
    private final List<String> names;

    IndexJoin(
        PlanNode left,
        Access access,
        JoinKind kind,
        List<BoundExpr> conditions,
        int[] leftOffsets,
        int[] offsets,
        int rightWidth,
        List<String> names,
        double rows,
        double cost) {
      super(rows, cost);
      this.left = left;
      this.access = access;
      this.kind = kind;
      this.conditions = conditions;
      this.leftOffsets = leftOffsets;
      this.offsets = offsets;
      this.rightWidth = rightWidth;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      Access.Prepared inner = access.prepare(new ExprCompiler(leftOffsets, Map.of(), env.params()));
      Eval residual = all(new ExprCompiler(offsets, Map.of(), env.params()), conditions);
      return new Operators.IndexNestedLoopJoin(left.build(env), inner, kind, residual, rightWidth);
    }

    @Override
    String label() {
      return "Index"
          + access.describe(names).replaceFirst("^IndexScan", "NestedLoopJoin")
          + " "
          + kind
          + (conditions.isEmpty() ? "" : " residual " + text(conditions, names));
    }

    @Override
    List<PlanNode> children() {
      return List.of(left);
    }
  }

  /**
   * Joins by hashing the right input and probing it with the key of every left row; the keys are
   * the two sides of the equalities in the join condition.
   */
  static final class HashJoin extends PlanNode {
    private final PlanNode left;
    private final PlanNode right;
    private final JoinKind kind;
    private final List<BoundExpr> leftKeys;
    private final List<BoundExpr> rightKeys;
    private final List<BoundExpr> residual;
    private final int[] leftOffsets;
    private final int[] rightOffsets;
    private final int[] offsets;
    private final int rightWidth;
    private final List<String> names;

    HashJoin(
        PlanNode left,
        PlanNode right,
        JoinKind kind,
        List<BoundExpr> leftKeys,
        List<BoundExpr> rightKeys,
        List<BoundExpr> residual,
        int[] leftOffsets,
        int[] rightOffsets,
        int[] offsets,
        int rightWidth,
        List<String> names,
        double rows,
        double cost) {
      super(rows, cost);
      this.left = left;
      this.right = right;
      this.kind = kind;
      this.leftKeys = leftKeys;
      this.rightKeys = rightKeys;
      this.residual = residual;
      this.leftOffsets = leftOffsets;
      this.rightOffsets = rightOffsets;
      this.offsets = offsets;
      this.rightWidth = rightWidth;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      ExprCompiler leftCompiler = new ExprCompiler(leftOffsets, Map.of(), env.params());
      ExprCompiler rightCompiler = new ExprCompiler(rightOffsets, Map.of(), env.params());
      List<Eval> leftEvals = new ArrayList<>();
      List<Eval> rightEvals = new ArrayList<>();
      for (int i = 0; i < leftKeys.size(); i++) {
        // A number compares as a double as soon as either side is one, so both are hashed as one.
        boolean asDouble =
            leftKeys.get(i).type() == SqlType.DOUBLE || rightKeys.get(i).type() == SqlType.DOUBLE;
        leftEvals.add(key(leftCompiler.compile(leftKeys.get(i)), asDouble));
        rightEvals.add(key(rightCompiler.compile(rightKeys.get(i)), asDouble));
      }
      Eval rest = all(new ExprCompiler(offsets, Map.of(), env.params()), residual);
      return new Operators.HashJoin(
          left.build(env), right.build(env), kind, leftEvals, rightEvals, rest, rightWidth);
    }

    /** Makes equal numbers hash alike: INT to DOUBLE where needed, and -0.0 to 0.0. */
    private static Eval key(Eval eval, boolean asDouble) {
      if (!asDouble) {
        return eval;
      }
      return row -> {
        Object value = eval.eval(row);
        if (value instanceof Long l) {
          return Values.noNegativeZero((double) l);
        }
        return value instanceof Double d ? Values.noNegativeZero(d) : value;
      };
    }

    @Override
    String label() {
      List<String> pairs = new ArrayList<>();
      for (int i = 0; i < leftKeys.size(); i++) {
        pairs.add(Exprs.text(leftKeys.get(i), names) + " = " + Exprs.text(rightKeys.get(i), names));
      }
      return "HashJoin "
          + kind
          + " on "
          + String.join(" AND ", pairs)
          + (residual.isEmpty() ? "" : " residual " + text(residual, names));
    }

    @Override
    List<PlanNode> children() {
      return List.of(left, right);
    }
  }

  // ---- stages above the joins ----

  /** WHERE conditions that could not be pushed down, or HAVING. */
  static final class Filter extends PlanNode {
    private final PlanNode input;
    private final List<BoundExpr> conditions;
    private final ExprCompiler.Layout layout;
    private final List<String> names;

    Filter(
        PlanNode input,
        List<BoundExpr> conditions,
        ExprCompiler.Layout layout,
        List<String> names,
        double rows) {
      super(rows, input.cost + input.rows * 0.1);
      this.input = input;
      this.conditions = conditions;
      this.layout = layout;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      return new Operators.Filter(input.build(env), all(layout.compiler(env.params()), conditions));
    }

    @Override
    String label() {
      return "Filter " + text(conditions, names);
    }

    @Override
    List<PlanNode> children() {
      return List.of(input);
    }
  }

  static final class Aggregate extends PlanNode {
    private final PlanNode input;
    private final List<BoundExpr> keys;
    private final List<BoundExpr.Aggregate> aggregates;
    private final int[] offsets;
    private final List<String> names;

    Aggregate(
        PlanNode input,
        List<BoundExpr> keys,
        List<BoundExpr.Aggregate> aggregates,
        int[] offsets,
        List<String> names,
        double rows) {
      super(rows, input.cost + input.rows * 0.2);
      this.input = input;
      this.keys = keys;
      this.aggregates = aggregates;
      this.offsets = offsets;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      ExprCompiler compiler = new ExprCompiler(offsets, Map.of(), env.params());
      List<Eval> keyEvals = keys.stream().map(compiler::compile).toList();
      List<AggregateOperator.Spec> specs = new ArrayList<>();
      for (BoundExpr.Aggregate aggregate : aggregates) {
        Eval argument = aggregate.arg() == null ? null : compiler.compile(aggregate.arg());
        specs.add(new AggregateOperator.Spec(aggregate.function(), argument, aggregate.distinct()));
      }
      return new AggregateOperator(input.build(env), keyEvals, specs);
    }

    @Override
    String label() {
      return "HashAggregate"
          + (keys.isEmpty()
              ? ""
              : " by "
                  + keys.stream().map(k -> Exprs.text(k, names)).collect(Collectors.joining(", ")))
          + " compute "
          + aggregates.stream().map(a -> Exprs.text(a, names)).collect(Collectors.joining(", "));
    }

    @Override
    List<PlanNode> children() {
      return List.of(input);
    }
  }

  /** Computes the select list followed by the ORDER BY keys. */
  static final class Project extends PlanNode {
    private final PlanNode input;
    private final List<BoundExpr> columns;
    private final int outputs;
    private final ExprCompiler.Layout layout;
    private final List<String> names;

    Project(
        PlanNode input,
        List<BoundExpr> columns,
        int outputs,
        ExprCompiler.Layout layout,
        List<String> names) {
      super(input.rows, input.cost + input.rows * 0.05);
      this.input = input;
      this.columns = columns;
      this.outputs = outputs;
      this.layout = layout;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      ExprCompiler compiler = layout.compiler(env.params());
      return new Operators.Project(
          input.build(env), columns.stream().map(compiler::compile).toList());
    }

    @Override
    String label() {
      return "Project "
          + columns.subList(0, outputs).stream()
              .map(c -> Exprs.text(c, names))
              .collect(Collectors.joining(", "));
    }

    @Override
    List<PlanNode> children() {
      return List.of(input);
    }
  }

  static final class Distinct extends PlanNode {
    private final PlanNode input;
    private final int width;

    Distinct(PlanNode input, int width) {
      super(Math.max(1, input.rows * 0.9), input.cost + input.rows * 0.2);
      this.input = input;
      this.width = width;
    }

    @Override
    Operator build(Env env) {
      return new Operators.Distinct(input.build(env), width);
    }

    @Override
    String label() {
      return "Distinct";
    }

    @Override
    List<PlanNode> children() {
      return List.of(input);
    }
  }

  static final class Sort extends PlanNode {
    private final PlanNode input;
    private final List<SortOperator.Key> keys;
    private final List<String> labels;

    Sort(PlanNode input, List<SortOperator.Key> keys, List<String> labels) {
      super(
          input.rows,
          input.cost
              + input.rows * Math.max(1, Math.log(Math.max(2, input.rows)) / Math.log(2)) * 0.1);
      this.input = input;
      this.keys = keys;
      this.labels = labels;
    }

    @Override
    Operator build(Env env) {
      return new SortOperator(input.build(env), keys, env.sortBudget(), env.tempDir());
    }

    @Override
    String label() {
      List<String> parts = new ArrayList<>();
      for (int i = 0; i < keys.size(); i++) {
        parts.add(labels.get(i) + (keys.get(i).descending() ? " DESC" : ""));
      }
      return "Sort " + String.join(", ", parts);
    }

    @Override
    List<PlanNode> children() {
      return List.of(input);
    }
  }

  static final class Limit extends PlanNode {
    private final PlanNode input;
    private final BoundExpr limit;
    private final BoundExpr offset;
    private final List<String> names;

    Limit(PlanNode input, BoundExpr limit, BoundExpr offset, List<String> names) {
      super(
          limit instanceof BoundExpr.Literal l && l.value() instanceof Long n
              ? Math.min(input.rows, n)
              : input.rows,
          input.cost);
      this.input = input;
      this.limit = limit;
      this.offset = offset;
      this.names = names;
    }

    @Override
    Operator build(Env env) {
      ExprCompiler compiler = new ExprCompiler(new int[0], Map.of(), env.params());
      return new Operators.Limit(
          input.build(env), constant(compiler, limit, -1), constant(compiler, offset, 0));
    }

    /** Evaluates a LIMIT or OFFSET expression; NULL or a negative value gives {@code fallback}. */
    private static long constant(ExprCompiler compiler, BoundExpr expr, long fallback) {
      if (expr == null) {
        return fallback;
      }
      Object value = compiler.compile(expr).eval(new Object[0]);
      return value instanceof Long l && l >= 0 ? l : fallback;
    }

    @Override
    String label() {
      return "Limit "
          + (limit == null ? "all" : Exprs.text(limit, names))
          + (offset == null ? "" : " offset " + Exprs.text(offset, names));
    }

    @Override
    List<PlanNode> children() {
      return List.of(input);
    }
  }
}
