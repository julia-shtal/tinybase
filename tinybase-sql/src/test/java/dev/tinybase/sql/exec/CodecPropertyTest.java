package dev.tinybase.sql.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.catalog.SqlType;
import java.util.Arrays;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

class CodecPropertyTest {

  private static final List<SqlType> TYPES =
      List.of(SqlType.INT, SqlType.DOUBLE, SqlType.TEXT, SqlType.BOOL);

  @Provide
  Arbitrary<Object[]> rows() {
    return Arbitraries.longs()
        .injectNull(0.2)
        .flatMap(
            i ->
                Arbitraries.doubles()
                    .filter(d -> !d.isNaN())
                    .injectNull(0.2)
                    .flatMap(
                        d ->
                            Arbitraries.strings()
                                .injectNull(0.2)
                                .flatMap(
                                    s ->
                                        Arbitraries.of(true, false)
                                            .injectNull(0.2)
                                            .map(b -> new Object[] {i, d, s, b}))));
  }

  @Property
  void rowsSurviveEncoding(@ForAll("rows") Object[] row) {
    assertThat(RowCodec.decode(RowCodec.encode(row, TYPES), TYPES)).isEqualTo(row);
  }

  @Property
  void keyOrderEqualsValueOrder(@ForAll("rows") Object[] a, @ForAll("rows") Object[] b) {
    for (int column = 0; column < TYPES.size(); column++) {
      byte[] ka = KeyCodec.encode(a, List.of(column), TYPES);
      byte[] kb = KeyCodec.encode(b, List.of(column), TYPES);

      int expected = Integer.signum(Values.compareNullsFirst(a[column], b[column]));
      int actual = Integer.signum(Arrays.compareUnsigned(ka, kb));

      assertThat(actual)
          .as("column %d of %s vs %s", column, Arrays.toString(a), Arrays.toString(b))
          .isEqualTo(expected);
    }
  }

  @Property
  void compositeKeysOrderByFirstColumnThenSecond(
      @ForAll("rows") Object[] a, @ForAll("rows") Object[] b) {
    byte[] ka = KeyCodec.encode(a, List.of(2, 0), TYPES);
    byte[] kb = KeyCodec.encode(b, List.of(2, 0), TYPES);

    int expected = Values.compareNullsFirst(a[2], b[2]);
    if (expected == 0) {
      expected = Values.compareNullsFirst(a[0], b[0]);
    }

    assertThat(Integer.signum(Arrays.compareUnsigned(ka, kb))).isEqualTo(Integer.signum(expected));
  }

  @Test
  void textWithZeroBytesKeepsItsOrder() {
    Object[] a = {null, null, "a", null};
    Object[] b = {null, null, "a\u0000b", null};
    Object[] c = {null, null, "a\u0001", null};

    byte[] ka = KeyCodec.encode(a, List.of(2), TYPES);
    byte[] kb = KeyCodec.encode(b, List.of(2), TYPES);
    byte[] kc = KeyCodec.encode(c, List.of(2), TYPES);

    assertThat(Arrays.compareUnsigned(ka, kb)).isNegative();
    assertThat(Arrays.compareUnsigned(kb, kc)).isNegative();
  }

  @Test
  void prefixEndBoundsEveryExtension() {
    assertThat(KeyCodec.prefixEnd(new byte[] {1, 2})).containsExactly(1, 3);
    assertThat(KeyCodec.prefixEnd(new byte[] {1, (byte) 0xFF})).containsExactly(2);
    assertThat(KeyCodec.prefixEnd(new byte[] {(byte) 0xFF})).isNull();
  }

  @Test
  void textCompareFollowsCodePointsNotUtf16() {
    String astral = new String(Character.toChars(0x1F600));
    String bmpHigh = "～";

    assertThat(Values.compare(astral, bmpHigh)).isPositive();
  }

  @Test
  void likeHandlesBacktrackingAndEdges() {
    assertThat(Values.like("abcabd", "%abd")).isTrue();
    assertThat(Values.like("", "%")).isTrue();
    assertThat(Values.like("", "_")).isFalse();
    assertThat(Values.like("abc", "a_c")).isTrue();
    assertThat(Values.like("abc", "a%b%c%")).isTrue();
    assertThat(Values.like("abc", "ab")).isFalse();
  }

  @Test
  void mismatchedComparisonIsRejected() {
    assertThatThrownBy(() -> Values.compare("a", 1L)).isInstanceOf(SqlExecutionException.class);
  }
}
