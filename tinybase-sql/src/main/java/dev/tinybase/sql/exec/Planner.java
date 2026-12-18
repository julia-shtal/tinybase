package dev.tinybase.sql.exec;

import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.ast.Statement.JoinKind;
import dev.tinybase.sql.bind.BoundExpr;
import dev.tinybase.sql.bind.BoundStatement.Join;
import dev.tinybase.sql.bind.BoundStatement.Order;
import dev.tinybase.sql.bind.BoundStatement.Output;
import dev.tinybase.sql.bind.BoundStatement.Select;
import dev.tinybase.sql.bind.BoundStatement.Source;
import dev.tinybase.sql.exec.ExprCompiler.Layout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Turns a bound SELECT into a physical plan, choosing by estimated cost:
 *
 * <ul>
 *   <li>the access path of every table: full scan, primary key range or secondary index slice, from
 *       the conditions that mention only that table;
 *   <li>the join algorithm of every join: nested loops (the right input is scanned again for each
 *       left row), an index nested-loop join (the right table is looked up in an index with values
 *       from the left row) or a hash join (the right input is hashed once on the columns of the
 *       equalities in the join condition and probed with every left row);
 *   <li>the join order, for inner joins of up to {@value #MAX_REORDERED} tables, by dynamic
 *       programming over left-deep orders. With a LEFT JOIN, or more tables, the written order is
 *       kept.
 * </ul>
 *
 * Conditions of WHERE and of inner ONs are pooled and applied as early as possible: a condition on
 * one table filters its scan, a condition on several tables is checked by the first join that has
 * all of them. Above the joins the plan is fixed: Filter, HashAggregate, Filter (HAVING), Project,
 * Distinct, Sort, Limit.
 */
final class Planner {

  /** Largest number of tables whose order is searched exhaustively. */
  static final int MAX_REORDERED = 4;

  /**
   * Most rows the planner lets a hash join hold in memory, by estimate. The join keeps its whole
   * right input; beyond this a join that can use nested loops or an index is safer.
   */
  static final double HASH_BUILD_MAX_ROWS = 1_000_000;

  /** A runnable plan; the first {@code width} columns of its rows are the answer. */
  record Plan(PlanNode root, List<String> names, int width) {}

  /**
   * The equalities usable as hash join keys (left and right side of each) and the other conditions.
   */
  private record Equalities(List<BoundExpr> left, List<BoundExpr> right, List<BoundExpr> rest) {}

  /** A plan for some tables, with the order in which their columns appear in its rows. */
  private record Joined(PlanNode node, List<Integer> order) {}

  private final PersistentCatalog catalog;
  private final Object[] params;

  Planner(PersistentCatalog catalog, Object[] params) {
    this.catalog = catalog;
    this.params = params;
  }

  /** The cheapest way to read the rows of {@code table} that satisfy {@code where}. */
  static Access accessFor(TableInfo table, BoundExpr where, Object[] params) {
    Estimator estimator = new Estimator(List.of(table), params);
    return Access.cheapest(
        Access.candidates(table, 0, Exprs.conjuncts(where), Set.of(), estimator));
  }

  Plan plan(Select select) {
    List<Source> sources = select.sources();
    List<TableInfo> tables =
        sources.stream().map(s -> catalog.tableInfo(s.table().name())).toList();
    List<String> names = sources.stream().map(Source::alias).toList();
    Estimator estimator = new Estimator(tables, params);
    Query query = new Query(select, tables, names, estimator);

    Joined joined = query.joinTree();
    PlanNode root = joined.node();
    int[] offsets = offsetsFor(tables, joined.order());
    Layout base = new Layout(offsets, Map.of());
    if (!query.leftover.isEmpty()) {
      double sel =
          query.leftover.stream().mapToDouble(estimator::selectivity).reduce(1, (a, b) -> a * b);
      root = new PlanNode.Filter(root, query.leftover, base, names, Math.max(1, root.rows * sel));
    }

    Layout top = base;
    if (select.aggregated()) {
      Map<BoundExpr, Integer> slots = new HashMap<>();
      root = aggregate(select, root, offsets, slots, names);
      top = new Layout(offsets, slots);
      if (select.having() != null) {
        root =
            new PlanNode.Filter(
                root, Exprs.conjuncts(select.having()), top, names, Math.max(1, root.rows / 3));
      }
    }

    List<BoundExpr> columns = new ArrayList<>();
    List<String> outputNames = new ArrayList<>();
    for (Output output : select.outputs()) {
      columns.add(output.expr());
      outputNames.add(output.name());
    }
    int answerWidth = columns.size();
    List<SortOperator.Key> keys = new ArrayList<>();
    List<String> sortLabels = new ArrayList<>();
    for (Order order : select.orderBy()) {
      keys.add(new SortOperator.Key(columns.size(), order.descending()));
      sortLabels.add(Exprs.text(order.expr(), names));
      columns.add(order.expr());
    }
    root = new PlanNode.Project(root, columns, answerWidth, top, names);
    if (select.distinct()) {
      root = new PlanNode.Distinct(root, answerWidth);
    }
    if (!keys.isEmpty()) {
      root = new PlanNode.Sort(root, keys, sortLabels);
    }
    if (select.limit() != null || select.offset() != null) {
      root = new PlanNode.Limit(root, select.limit(), select.offset(), names);
    }
    return new Plan(root, outputNames, answerWidth);
  }

  private static PlanNode aggregate(
      Select select,
      PlanNode input,
      int[] offsets,
      Map<BoundExpr, Integer> slots,
      List<String> names) {
    Set<BoundExpr.Aggregate> found = new LinkedHashSet<>();
    for (Output output : select.outputs()) {
      Exprs.aggregates(output.expr(), found);
    }
    Exprs.aggregates(select.having(), found);
    for (Order order : select.orderBy()) {
      Exprs.aggregates(order.expr(), found);
    }
    List<BoundExpr> keys = new ArrayList<>();
    for (BoundExpr key : select.groupBy()) {
      slots.putIfAbsent(key, keys.size());
      keys.add(key);
    }
    List<BoundExpr.Aggregate> aggregates = new ArrayList<>();
    for (BoundExpr.Aggregate aggregate : found) {
      slots.put(aggregate, keys.size() + aggregates.size());
      aggregates.add(aggregate);
    }
    double groups = keys.isEmpty() ? 1 : Math.max(1, input.rows * 0.3);
    return new PlanNode.Aggregate(input, keys, aggregates, offsets, names, groups);
  }

  /** Position of the first column of each source in rows that list the sources in {@code order}. */
  private static int[] offsetsFor(List<TableInfo> tables, List<Integer> order) {
    int[] offsets = new int[tables.size()];
    java.util.Arrays.fill(offsets, -1);
    int next = 0;
    for (int source : order) {
      offsets[source] = next;
      next += tables.get(source).types.size();
    }
    return offsets;
  }

  /** The planning of the FROM clause of one query. */
  private final class Query {
    final Select select;
    final List<TableInfo> tables;
    final List<String> names;
    final Estimator estimator;
    final boolean allInner;

    /** Conditions pooled for placement; for outer joins only those of WHERE. */
    final List<BoundExpr> pool = new ArrayList<>();

    final List<List<BoundExpr>> single = new ArrayList<>();
    final List<PlanNode.Scan> scans = new ArrayList<>();

    /** Conditions that no scan or join applies; they filter the joined rows. */
    final List<BoundExpr> leftover = new ArrayList<>();

    Query(Select select, List<TableInfo> tables, List<String> names, Estimator estimator) {
      this.select = select;
      this.tables = tables;
      this.names = names;
      this.estimator = estimator;
      this.allInner = select.joins().stream().allMatch(j -> j.kind() == JoinKind.INNER);
      Exprs.conjuncts(select.where(), pool);
      if (allInner) {
        for (Join join : select.joins()) {
          Exprs.conjuncts(join.on(), pool);
        }
      }
      for (int i = 0; i < tables.size(); i++) {
        single.add(new ArrayList<>());
      }
      for (BoundExpr condition : pool) {
        Set<Integer> used = Exprs.sources(condition);
        if (used.size() == 1 && (allInner || used.contains(0))) {
          single.get(used.iterator().next()).add(condition);
        } else if (used.isEmpty() || !allInner) {
          leftover.add(condition);
        }
      }
    }

    Joined joinTree() {
      int n = tables.size();
      if (n == 0) {
        return new Joined(new PlanNode.SingleRow(), List.of());
      }
      for (int i = 0; i < n; i++) {
        scans.add(scan(i));
      }
      if (!allInner) {
        return writtenOrder(true);
      }
      if (n == 1) {
        return new Joined(scans.get(0), List.of(0));
      }
      return n <= MAX_REORDERED ? bestOrder() : writtenOrder(false);
    }

    private Joined writtenOrder(boolean outer) {
      Joined joined = new Joined(scans.get(0), List.of(0));
      for (int k = 0; k < select.joins().size(); k++) {
        Join join = select.joins().get(k);
        List<BoundExpr> conditions =
            outer
                ? Exprs.conjuncts(join.on())
                : joinConditions(Set.copyOf(upTo(join.source())), join.source());
        joined = extend(joined, join.source(), join.kind(), conditions);
      }
      return joined;
    }

    private List<Integer> upTo(int source) {
      List<Integer> list = new ArrayList<>();
      for (int i = 0; i <= source; i++) {
        list.add(i);
      }
      return list;
    }

    /** Conditions on several tables, all within {@code present}, that mention {@code added}. */
    private List<BoundExpr> joinConditions(Set<Integer> present, int added) {
      List<BoundExpr> conditions = new ArrayList<>();
      for (BoundExpr condition : pool) {
        Set<Integer> used = Exprs.sources(condition);
        if (used.size() > 1 && present.containsAll(used) && used.contains(added)) {
          conditions.add(condition);
        }
      }
      return conditions;
    }

    /** Dynamic programming over subsets of tables, extending by one table at a time. */
    private Joined bestOrder() {
      int n = tables.size();
      Joined[] best = new Joined[1 << n];
      for (int mask = 1; mask < (1 << n); mask++) {
        if (Integer.bitCount(mask) == 1) {
          int i = Integer.numberOfTrailingZeros(mask);
          best[mask] = new Joined(scans.get(i), List.of(i));
          continue;
        }
        Set<Integer> present = new TreeSet<>();
        for (int i = 0; i < n; i++) {
          if ((mask & (1 << i)) != 0) {
            present.add(i);
          }
        }
        for (int t : present) {
          Joined left = best[mask ^ (1 << t)];
          Joined candidate = extend(left, t, JoinKind.INNER, joinConditions(present, t));
          if (best[mask] == null || candidate.node().cost < best[mask].node().cost) {
            best[mask] = candidate;
          }
        }
      }
      return best[(1 << n) - 1];
    }

    private PlanNode.Scan scan(int source) {
      TableInfo table = tables.get(source);
      List<BoundExpr> filters = single.get(source);
      Access access =
          Access.cheapest(Access.candidates(table, source, filters, Set.of(), estimator));
      double selectivity = product(filters);
      double rows = Math.max(1, estimator.rows(source) * selectivity);
      double cost = access.cost + (filters.isEmpty() ? 0 : access.matched * 0.1);
      int[] offsets = offsetsFor(tables, List.of(source));
      return new PlanNode.Scan(access, filters, offsets, names, rows, cost);
    }

    private double product(List<BoundExpr> conditions) {
      double product = 1;
      for (BoundExpr condition : conditions) {
        product *= estimator.selectivity(condition);
      }
      return product;
    }

    /**
     * Joins table {@code t} to {@code left}, by the cheaper of nested loops and an index lookup.
     */
    private Joined extend(Joined left, int t, JoinKind kind, List<BoundExpr> conditions) {
      List<Integer> order = new ArrayList<>(left.order());
      order.add(t);
      int[] offsets = offsetsFor(tables, order);
      int[] leftOffsets = offsetsFor(tables, left.order());
      int rightWidth = tables.get(t).types.size();
      PlanNode.Scan right = scans.get(t);
      PlanNode leftNode = left.node();

      double rows = leftNode.rows * right.rows * product(conditions);
      if (kind == JoinKind.LEFT) {
        rows = Math.max(rows, leftNode.rows);
      }
      rows = Math.max(1, rows);

      double loopCost =
          leftNode.cost + leftNode.rows * right.cost + leftNode.rows * right.rows * 0.1;
      PlanNode best =
          new PlanNode.NestedLoop(
              leftNode, right, kind, conditions, offsets, rightWidth, names, rows, loopCost);

      List<BoundExpr> lookup = new ArrayList<>(conditions);
      if (kind == JoinKind.INNER) {
        lookup.addAll(single.get(t));
      }
      List<Access> candidates =
          Access.candidates(tables.get(t), t, lookup, new TreeSet<>(left.order()), estimator);
      if (!candidates.isEmpty()) {
        Access access = Access.cheapest(candidates);
        double indexCost = leftNode.cost + leftNode.rows * (access.cost + access.matched * 0.1);
        if (indexCost < loopCost) {
          best =
              new PlanNode.IndexJoin(
                  leftNode,
                  access,
                  kind,
                  lookup,
                  leftOffsets,
                  offsets,
                  rightWidth,
                  names,
                  rows,
                  indexCost);
        }
      }
      Equalities keys = equalities(conditions, left.order(), t);
      if (keys != null && right.rows <= HASH_BUILD_MAX_ROWS) {
        double hashCost =
            leftNode.cost + right.cost + right.rows * 0.2 + leftNode.rows * 0.1 + rows * 0.1;
        if (hashCost < best.cost) {
          best =
              new PlanNode.HashJoin(
                  leftNode,
                  right,
                  kind,
                  keys.left(),
                  keys.right(),
                  keys.rest(),
                  leftOffsets,
                  offsetsFor(tables, List.of(t)),
                  offsets,
                  rightWidth,
                  names,
                  rows,
                  hashCost);
        }
      }
      return new Joined(best, order);
    }

    /**
     * The conditions of a join split into the equalities between an expression of the tables
     * already joined and an expression of the table {@code t}, which a hash join can use as keys,
     * and the rest; null if there is no such equality.
     */
    private Equalities equalities(List<BoundExpr> conditions, List<Integer> joined, int t) {
      List<BoundExpr> leftKeys = new ArrayList<>();
      List<BoundExpr> rightKeys = new ArrayList<>();
      List<BoundExpr> rest = new ArrayList<>();
      Set<Integer> present = Set.copyOf(joined);
      for (BoundExpr condition : conditions) {
        if (condition instanceof BoundExpr.Binary b && b.op() == BinaryOp.EQ) {
          Set<Integer> a = Exprs.sources(b.left());
          Set<Integer> c = Exprs.sources(b.right());
          if (!a.isEmpty() && present.containsAll(a) && c.equals(Set.of(t))) {
            leftKeys.add(b.left());
            rightKeys.add(b.right());
            continue;
          }
          if (!c.isEmpty() && present.containsAll(c) && a.equals(Set.of(t))) {
            leftKeys.add(b.right());
            rightKeys.add(b.left());
            continue;
          }
        }
        rest.add(condition);
      }
      return leftKeys.isEmpty() ? null : new Equalities(leftKeys, rightKeys, rest);
    }
  }
}
