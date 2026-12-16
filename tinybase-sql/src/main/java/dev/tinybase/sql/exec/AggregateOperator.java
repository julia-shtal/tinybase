package dev.tinybase.sql.exec;

import dev.tinybase.sql.bind.AggFunc;
import dev.tinybase.sql.exec.ExprCompiler.Eval;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hash aggregation. Reads the whole input, groups rows by the key expressions and emits one row per
 * group: the key values followed by the aggregate results. Without key expressions there is always
 * exactly one group, even for empty input.
 */
final class AggregateOperator implements Operator {

  /** One aggregate call; {@code argument} is null for {@code COUNT(*)}. */
  record Spec(AggFunc function, Eval argument, boolean distinct) {}

  private final Operator input;
  private final List<Eval> keys;
  private final List<Spec> specs;
  private Iterator<Map.Entry<List<Object>, Accumulator[]>> groups;

  AggregateOperator(Operator input, List<Eval> keys, List<Spec> specs) {
    this.input = input;
    this.keys = keys;
    this.specs = specs;
  }

  @Override
  public void open() {
    Map<List<Object>, Accumulator[]> table = new LinkedHashMap<>();
    input.open();
    try {
      Object[] row;
      while ((row = input.next()) != null) {
        List<Object> key = new ArrayList<>(keys.size());
        for (Eval k : keys) {
          key.add(k.eval(row));
        }
        Accumulator[] accumulators = table.computeIfAbsent(key, k -> newAccumulators());
        for (Accumulator accumulator : accumulators) {
          accumulator.add(row);
        }
      }
    } finally {
      input.close();
    }
    if (keys.isEmpty() && table.isEmpty()) {
      table.put(List.of(), newAccumulators());
    }
    groups = table.entrySet().iterator();
  }

  @Override
  public Object[] next() {
    if (!groups.hasNext()) {
      return null;
    }
    Map.Entry<List<Object>, Accumulator[]> group = groups.next();
    Object[] out = new Object[keys.size() + specs.size()];
    int i = 0;
    for (Object value : group.getKey()) {
      out[i++] = value;
    }
    for (Accumulator accumulator : group.getValue()) {
      out[i++] = accumulator.result();
    }
    return out;
  }

  @Override
  public void close() {
    groups = null;
  }

  private Accumulator[] newAccumulators() {
    Accumulator[] accumulators = new Accumulator[specs.size()];
    for (int i = 0; i < accumulators.length; i++) {
      accumulators[i] = new Accumulator(specs.get(i));
    }
    return accumulators;
  }

  /** The running state of one aggregate in one group. NULL arguments are ignored. */
  private static final class Accumulator {
    private final Spec spec;
    private final Set<Object> seen;
    private long count;
    private long longSum;
    private double doubleSum;
    private boolean doubles;
    private Object extreme;

    Accumulator(Spec spec) {
      this.spec = spec;
      this.seen = spec.distinct() ? new HashSet<>() : null;
    }

    void add(Object[] row) {
      if (spec.argument() == null) {
        count++;
        return;
      }
      Object value = spec.argument().eval(row);
      if (value == null || (seen != null && !seen.add(value))) {
        return;
      }
      count++;
      switch (spec.function()) {
        case SUM, AVG -> accumulate(value);
        case MIN ->
            extreme = extreme == null || Values.compare(value, extreme) < 0 ? value : extreme;
        case MAX ->
            extreme = extreme == null || Values.compare(value, extreme) > 0 ? value : extreme;
        case COUNT -> {}
      }
    }

    private void accumulate(Object value) {
      if (value instanceof Long l) {
        longSum = Math.addExact(longSum, l);
        doubleSum += l;
      } else {
        doubles = true;
        doubleSum += (Double) value;
      }
    }

    Object result() {
      return switch (spec.function()) {
        case COUNT -> count;
        case SUM -> count == 0 ? null : doubles ? (Object) doubleSum : (Object) longSum;
        case AVG -> count == 0 ? null : (Object) (doubleSum / count);
        case MIN, MAX -> extreme;
      };
    }
  }
}
