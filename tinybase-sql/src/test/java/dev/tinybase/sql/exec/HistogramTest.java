package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class HistogramTest {

  private static Histogram of(List<?> values) {
    Histogram.Sampler sampler = new Histogram.Sampler(1);
    values.forEach(sampler::add);
    return sampler.build();
  }

  /** The exact share of {@code values} for which {@code inRange} holds. */
  private static double exact(List<Long> values, java.util.function.LongPredicate inRange) {
    return values.stream().filter(v -> inRange.test(v)).count() / (double) values.size();
  }

  @Test
  void uniformValuesGiveProportionalRanges() {
    List<Long> values = new ArrayList<>();
    for (long i = 1; i <= 10_000; i++) {
      values.add(i);
    }
    Histogram h = of(values);

    assertThat(h.between(null, false, 2500L, false)).isCloseTo(0.25, within(0.03));
    assertThat(h.between(1000L, true, 2000L, true)).isCloseTo(0.10, within(0.03));
    assertThat(h.between(9000L, false, null, false)).isCloseTo(0.10, within(0.03));
  }

  @Test
  void skewedValuesAreEstimatedFarBetterThanTheDefaultOneThird() {
    Random random = new Random(5);
    List<Long> values = new ArrayList<>();
    for (int i = 0; i < 9_000; i++) {
      values.add((long) random.nextInt(100));
    }
    for (int i = 0; i < 1_000; i++) {
      values.add(1_000_000L + random.nextInt(1_000_000));
    }
    Histogram h = of(values);

    for (long limit : new long[] {50, 99, 1_000, 1_500_000, 1_900_000}) {
      double estimate = h.between(limit, false, null, false);
      double truth = exact(values, v -> v > limit);
      assertThat(estimate).as("value > %d", limit).isCloseTo(truth, within(0.05));
    }
    assertThat(h.between(1000L, false, null, false)).isLessThan(0.15);
  }

  @Test
  void limitsOutsideTheValuesGiveNothingOrEverything() {
    Histogram h = of(List.of(10L, 20L, 30L, 40L, 50L));

    assertThat(h.between(null, false, 5L, true)).isZero();
    assertThat(h.between(51L, true, null, false)).isZero();
    assertThat(h.between(null, false, 99L, true)).isEqualTo(1);
    assertThat(h.between(-99L, true, null, false)).isEqualTo(1);
    assertThat(h.between(30L, true, 20L, true)).isZero();
  }

  @Test
  void aColumnWithOneValueIsAllOrNothing() {
    Histogram h = of(List.of(7L, 7L, 7L, 7L));

    assertThat(h.between(null, false, 7L, true)).isEqualTo(1);
    assertThat(h.between(null, false, 7L, false)).isZero();
    assertThat(h.between(7L, true, 7L, true)).isEqualTo(1);
    assertThat(h.between(7L, false, null, false)).isZero();
  }

  @Test
  void integerAndDoubleLimitsCompareAsNumbers() {
    List<Object> values = new ArrayList<>();
    for (int i = 0; i < 1000; i++) {
      values.add(i * 0.5);
    }
    Histogram h = of(values);

    assertThat(h.between(null, false, 250L, false)).isCloseTo(0.5, within(0.03));
    assertThat(h.between(null, false, 250.0, false)).isCloseTo(0.5, within(0.03));
  }

  @Test
  void textValuesAreEstimatedByTheirOrder() {
    List<Object> values = new ArrayList<>();
    for (int i = 0; i < 2600; i++) {
      values.add(String.valueOf((char) ('a' + i / 100)) + i);
    }
    Histogram h = of(values);

    assertThat(h.between(null, false, "n", false)).isCloseTo(0.5, within(0.05));
    assertThat(h.between("x", true, null, false)).isCloseTo(3.0 / 26, within(0.05));
  }

  @Test
  void limitsOfTheWrongTypeAreReportedAsUnknown() {
    Histogram h = of(List.of(1L, 2L, 3L));

    assertThat(h.between("abc", true, null, false)).isEqualTo(-1);
  }

  @Test
  void tooFewValuesGiveNoHistogram() {
    assertThat(of(List.of())).isNull();
    assertThat(of(List.of(1L))).isNull();
    assertThat(of(List.of(1L, 2L))).isNotNull();
  }

  @Test
  void theSampleOfALargeColumnIsRepeatableAndRepresentative() {
    List<Long> values = new ArrayList<>();
    for (long i = 0; i < 200_000; i++) {
      values.add(i);
    }
    Histogram first = of(values);
    Histogram second = of(values);

    assertThat(first).isEqualTo(second);
    assertThat(first.bounds()).hasSize(Histogram.BUCKETS + 1);
    assertThat(first.between(null, false, 50_000L, false)).isCloseTo(0.25, within(0.04));
  }

  @Test
  void longTextBoundsAreShortenedWithoutBreakingTheOrder() {
    String long1 = "a".repeat(500) + "1";
    String long2 = "a".repeat(500) + "2";
    String long3 = "b".repeat(500);
    Histogram h = of(List.of(long1, long2, long3));

    assertThat(h.bounds())
        .allSatisfy(b -> assertThat(((String) b).length()).isLessThanOrEqualTo(64));
    assertThat(h.bounds()).isSorted();
  }

  @Test
  void statisticsSurviveWritingAndReading() throws IOException {
    TableStats stats =
        new TableStats(
            5,
            List.of(5L, 3L, 2L),
            List.of(0L, 1L, 0L),
            java.util.Arrays.asList(of(List.of(1L, 2L, 3L)), of(List.of("a", "b")), null));

    TableStats read = roundTrip(stats);

    assertThat(read).isEqualTo(stats);
    assertThat(read.histograms().get(2)).isNull();
  }

  @Test
  void statisticsWrittenBeforeHistogramsExistedCanStillBeRead() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      out.writeLong(10);
      out.writeInt(2);
      out.writeLong(10);
      out.writeLong(0);
      out.writeLong(4);
      out.writeLong(2);
    }

    TableStats read =
        TableStats.readFrom(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));

    assertThat(read.rows()).isEqualTo(10);
    assertThat(read.distinct()).containsExactly(10L, 4L);
    assertThat(read.nulls()).containsExactly(0L, 2L);
    assertThat(read.histograms()).containsExactly(null, null);
  }

  private static TableStats roundTrip(TableStats stats) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      stats.writeTo(out);
    }
    return TableStats.readFrom(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
  }
}
