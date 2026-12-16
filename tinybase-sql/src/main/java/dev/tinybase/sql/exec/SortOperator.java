package dev.tinybase.sql.exec;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * External merge sort. Rows are collected until their estimated size exceeds the memory budget;
 * each full batch is sorted and written to a temporary file as a run. At the end the runs (and the
 * last in-memory batch) are merged. Ties keep input order: the sort is stable.
 */
final class SortOperator implements Operator {

  /** A sort key: the column to compare and its direction. NULL sorts first in ascending order. */
  record Key(int column, boolean descending) {}

  private final Operator input;
  private final Comparator<Object[]> order;
  private final long memoryBudget;
  private final Path tempDir;
  private final List<Path> runs = new ArrayList<>();
  private Iterator<Object[]> output;
  private final List<RunReader> readers = new ArrayList<>();

  SortOperator(Operator input, List<Key> keys, long memoryBudget, Path tempDir) {
    this.input = input;
    this.memoryBudget = memoryBudget;
    this.tempDir = tempDir;
    Comparator<Object[]> comparator = (a, b) -> 0;
    for (Key key : keys) {
      Comparator<Object[]> one =
          (a, b) -> Values.compareNullsFirst(a[key.column()], b[key.column()]);
      comparator = comparator.thenComparing(key.descending() ? one.reversed() : one);
    }
    this.order = comparator;
  }

  @Override
  public void open() {
    List<Object[]> batch = new ArrayList<>();
    long used = 0;
    input.open();
    try {
      Object[] row;
      while ((row = input.next()) != null) {
        batch.add(row);
        used += estimate(row);
        if (used > memoryBudget) {
          spill(batch);
          batch = new ArrayList<>();
          used = 0;
        }
      }
    } finally {
      input.close();
    }
    batch.sort(order);
    if (runs.isEmpty()) {
      output = batch.iterator();
    } else {
      List<Object[]> last = batch;
      output = merge(last);
    }
  }

  @Override
  public Object[] next() {
    return output.hasNext() ? output.next() : null;
  }

  @Override
  public void close() {
    output = null;
    for (RunReader reader : readers) {
      reader.close();
    }
    readers.clear();
    for (Path run : runs) {
      try {
        Files.deleteIfExists(run);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    runs.clear();
  }

  /** Number of runs written to disk so far; for tests. */
  int spilledRuns() {
    return runs.size();
  }

  private void spill(List<Object[]> batch) {
    batch.sort(order);
    try {
      Path run = Files.createTempFile(tempDir, "tinybase-sort-", ".run");
      runs.add(run);
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(run)))) {
        for (Object[] row : batch) {
          RowIo.write(out, row);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private Iterator<Object[]> merge(List<Object[]> memoryRun) {
    record Head(Object[] row, int run, Iterator<Object[]> source) {}
    Comparator<Head> byRow =
        Comparator.<Head, Object[]>comparing(Head::row, order).thenComparingInt(Head::run);
    PriorityQueue<Head> queue = new PriorityQueue<>(byRow);
    List<Iterator<Object[]>> sources = new ArrayList<>();
    for (Path run : runs) {
      RunReader reader = new RunReader(run);
      readers.add(reader);
      sources.add(reader);
    }
    sources.add(memoryRun.iterator());
    for (int i = 0; i < sources.size(); i++) {
      Iterator<Object[]> source = sources.get(i);
      if (source.hasNext()) {
        queue.add(new Head(source.next(), i, source));
      }
    }
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return !queue.isEmpty();
      }

      @Override
      public Object[] next() {
        Head head = queue.poll();
        if (head.source().hasNext()) {
          queue.add(new Head(head.source().next(), head.run(), head.source()));
        }
        return head.row();
      }
    };
  }

  private static long estimate(Object[] row) {
    long size = 32;
    for (Object value : row) {
      size += value instanceof String s ? 40 + 2L * s.length() : 16;
    }
    return size;
  }

  /** Reads the rows of one run file. */
  private static final class RunReader implements Iterator<Object[]> {
    private final DataInputStream in;
    private Object[] ahead;

    RunReader(Path path) {
      try {
        in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      advance();
    }

    @Override
    public boolean hasNext() {
      return ahead != null;
    }

    @Override
    public Object[] next() {
      Object[] row = ahead;
      advance();
      return row;
    }

    void close() {
      try {
        in.close();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private void advance() {
      try {
        ahead = RowIo.read(in);
      } catch (EOFException e) {
        ahead = null;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }
}
