package dev.tinybase.sql.exec;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What ANALYZE found out about a table: its row count and, for every column, the number of distinct
 * non-NULL values, the number of NULLs and a histogram of the values (null for columns without one,
 * such as BOOL). The planner treats them as estimates; they go stale as the table changes.
 */
record TableStats(long rows, List<Long> distinct, List<Long> nulls, List<Histogram> histograms) {

  private static final int LONG = 0;
  private static final int DOUBLE = 1;
  private static final int TEXT = 2;

  TableStats {
    distinct = List.copyOf(distinct);
    nulls = List.copyOf(nulls);
    histograms = Collections.unmodifiableList(new ArrayList<>(histograms));
  }

  /** Statistics without histograms, as written before they existed. */
  TableStats(long rows, List<Long> distinct, List<Long> nulls) {
    this(rows, distinct, nulls, Collections.nCopies(distinct.size(), null));
  }

  /**
   * Writes the row count and the distinct and NULL counts of every column, then the histograms.
   * Statistics from before histograms existed end after the counts, so a reader can tell them apart
   * by the end of the data.
   */
  void writeTo(DataOutputStream out) throws IOException {
    out.writeLong(rows);
    out.writeInt(distinct.size());
    for (int i = 0; i < distinct.size(); i++) {
      out.writeLong(distinct.get(i));
      out.writeLong(nulls.get(i));
    }
    for (Histogram histogram : histograms) {
      List<Object> bounds = histogram == null ? List.of() : histogram.bounds();
      out.writeInt(bounds.size());
      for (Object bound : bounds) {
        switch (bound) {
          case Long l -> {
            out.writeByte(LONG);
            out.writeLong(l);
          }
          case Double d -> {
            out.writeByte(DOUBLE);
            out.writeDouble(d);
          }
          case String s -> {
            out.writeByte(TEXT);
            out.writeUTF(s);
          }
          default -> throw new IllegalStateException("no histogram of " + bound.getClass());
        }
      }
    }
  }

  static TableStats readFrom(DataInputStream in) throws IOException {
    long rows = in.readLong();
    int columns = in.readInt();
    List<Long> distinct = new ArrayList<>();
    List<Long> nulls = new ArrayList<>();
    for (int i = 0; i < columns; i++) {
      distinct.add(in.readLong());
      nulls.add(in.readLong());
    }
    if (in.available() == 0) {
      return new TableStats(rows, distinct, nulls);
    }
    List<Histogram> histograms = new ArrayList<>();
    for (int i = 0; i < columns; i++) {
      int count = in.readInt();
      List<Object> bounds = new ArrayList<>();
      for (int b = 0; b < count; b++) {
        bounds.add(
            switch (in.readByte()) {
              case LONG -> in.readLong();
              case DOUBLE -> in.readDouble();
              case TEXT -> in.readUTF();
              default -> throw new IOException("unknown histogram value type");
            });
      }
      histograms.add(count == 0 ? null : new Histogram(bounds));
    }
    return new TableStats(rows, distinct, nulls, histograms);
  }
}
