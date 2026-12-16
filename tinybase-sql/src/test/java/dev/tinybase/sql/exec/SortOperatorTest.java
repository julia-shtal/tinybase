package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SortOperatorTest {

  @TempDir Path dir;

  private static Operator rows(List<Object[]> data) {
    return new Operator() {
      private Iterator<Object[]> it;

      @Override
      public void open() {
        it = data.iterator();
      }

      @Override
      public Object[] next() {
        return it.hasNext() ? it.next() : null;
      }

      @Override
      public void close() {}
    };
  }

  private static List<Object[]> drain(Operator op) {
    List<Object[]> out = new ArrayList<>();
    Object[] row;
    while ((row = op.next()) != null) {
      out.add(row);
    }
    return out;
  }

  @Test
  void sortsInMemoryWhenBudgetAllows() {
    List<Object[]> data = List.of(new Object[] {3L}, new Object[] {null}, new Object[] {1L});
    SortOperator sort =
        new SortOperator(rows(data), List.of(new SortOperator.Key(0, false)), 1 << 20, dir);

    sort.open();
    List<Object[]> out = drain(sort);
    sort.close();

    assertThat(sort.spilledRuns()).isZero();
    assertThat(out).extracting(r -> r[0]).containsExactly(null, 1L, 3L);
  }

  @Test
  void spillsRunsAndMergesThemStably() throws IOException {
    Random random = new Random(7);
    List<Object[]> data = new ArrayList<>();
    for (int i = 0; i < 3000; i++) {
      data.add(
          new Object[] {
            random.nextInt(50) == 0 ? null : (long) random.nextInt(40),
            (long) i,
            random.nextBoolean() ? "text " + i : "é" + i,
            random.nextDouble(),
            i % 2 == 0
          });
    }
    SortOperator sort =
        new SortOperator(rows(data), List.of(new SortOperator.Key(0, true)), 20_000, dir);

    sort.open();
    List<Object[]> out = drain(sort);
    int runs = sort.spilledRuns();
    try (Stream<Path> files = Files.list(dir)) {
      assertThat(files.count()).isEqualTo(runs);
    }
    sort.close();

    assertThat(runs).isGreaterThan(2);
    assertThat(out).hasSize(3000);
    for (int i = 1; i < out.size(); i++) {
      int order = Values.compareNullsFirst(out.get(i - 1)[0], out.get(i)[0]);
      assertThat(order).isGreaterThanOrEqualTo(0);
      if (order == 0) {
        assertThat((Long) out.get(i - 1)[1]).isLessThan((Long) out.get(i)[1]);
      }
    }
    try (Stream<Path> files = Files.list(dir)) {
      assertThat(files.count()).isZero();
    }
  }
}
