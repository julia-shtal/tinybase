package dev.tinybase.sql.exec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * An equi-depth histogram of the non-NULL values of one column: {@code bounds} holds the values at
 * the 0/n, 1/n, ... n/n quantiles of a sample, so every one of the {@code n} buckets between two
 * neighbouring bounds holds about the same share of the rows. That makes range estimates good on
 * skewed data, where "a third of the rows" is badly wrong.
 *
 * <p>Inside a bucket numbers are assumed to be spread evenly, other values are placed in the
 * middle.
 */
record Histogram(List<Object> bounds) {

  /** Number of buckets of a histogram built from a large enough sample. */
  static final int BUCKETS = 32;

  /** Number of values per column that ANALYZE keeps to build the histogram from. */
  static final int SAMPLE = 4096;

  Histogram {
    bounds = List.copyOf(bounds);
  }

  /** Keeps a uniform random sample of at most {@link #SAMPLE} values of a stream of values. */
  static final class Sampler {
    private final List<Object> sample = new ArrayList<>();
    private final Random random;
    private long seen;

    /** A fixed seed makes ANALYZE give the same statistics for the same data. */
    Sampler(long seed) {
      this.random = new Random(seed);
    }

    void add(Object value) {
      seen++;
      if (sample.size() < SAMPLE) {
        sample.add(value);
      } else {
        long slot = random.nextLong(seen);
        if (slot < SAMPLE) {
          sample.set((int) slot, value);
        }
      }
    }

    /** The histogram of the sample, or null when there are too few values to be useful. */
    Histogram build() {
      if (sample.size() < 2) {
        return null;
      }
      List<Object> sorted = new ArrayList<>(sample);
      Collections.sort(sorted, Values::compare);
      int buckets = Math.min(BUCKETS, sorted.size() - 1);
      List<Object> bounds = new ArrayList<>();
      for (int i = 0; i <= buckets; i++) {
        bounds.add(
            shorten(sorted.get((int) Math.round((double) i * (sorted.size() - 1) / buckets))));
      }
      return new Histogram(bounds);
    }
  }

  /** Longest text kept in a bound; a prefix of a text sorts no later than the text itself. */
  private static final int MAX_TEXT = 64;

  private static Object shorten(Object value) {
    if (value instanceof String s && s.codePointCount(0, s.length()) > MAX_TEXT) {
      return s.substring(0, s.offsetByCodePoints(0, MAX_TEXT));
    }
    return value;
  }

  private int buckets() {
    return bounds.size() - 1;
  }

  /** The fraction of non-NULL values below {@code value}, or at most it if {@code inclusive}. */
  double fractionBelow(Object value, boolean inclusive) {
    int n = buckets();
    int passed = 0;
    for (Object bound : bounds) {
      int c = Values.compare(bound, value);
      if (c < 0 || inclusive && c == 0) {
        passed++;
      } else {
        break;
      }
    }
    if (passed == 0) {
      return 0;
    }
    if (passed == bounds.size()) {
      return 1;
    }
    return Math.min(
        1, (passed - 1 + position(bounds.get(passed - 1), bounds.get(passed), value)) / n);
  }

  /** Where {@code value} lies between two bounds, from 0 to 1. */
  private static double position(Object low, Object high, Object value) {
    if (low instanceof Number l && high instanceof Number h && value instanceof Number v) {
      double width = h.doubleValue() - l.doubleValue();
      if (width > 0) {
        return Math.max(0, Math.min(1, (v.doubleValue() - l.doubleValue()) / width));
      }
    }
    return 0.5;
  }

  /**
   * The fraction of non-NULL values within the limits; a null limit is open.
   *
   * @return the fraction, or -1 if a limit cannot be compared with the values of this column
   */
  double between(Object low, boolean lowInclusive, Object high, boolean highInclusive) {
    try {
      double upper = high == null ? 1 : fractionBelow(high, highInclusive);
      double lower = low == null ? 0 : fractionBelow(low, !lowInclusive);
      return Math.max(0, upper - lower);
    } catch (SqlExecutionException e) {
      return -1;
    }
  }
}
