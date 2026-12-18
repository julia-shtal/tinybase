package dev.tinybase.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.sql.SqlSyntaxException;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.exec.ConstraintViolationException;
import dev.tinybase.sql.exec.SqlExecutionException;
import dev.tinybase.storage.StorageException;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class UnitTest {

  // ---- placeholders ----

  @Test
  void dollarParametersBecomeQuestionMarksInOrderOfAppearance() {
    Placeholders p = Placeholders.rewrite("SELECT $2, $1 FROM t WHERE a = $1");
    assertThat(p.sql()).isEqualTo("SELECT ?, ? FROM t WHERE a = ?");
    assertThat(p.order()).containsExactly(2, 1, 1);
    assertThat(p.count()).isEqualTo(2);
    assertThat(p.arrange(new Object[] {"one", "two"})).containsExactly("two", "one", "one");
  }

  @Test
  void dollarSignsInStringsNamesAndCommentsAreLeftAlone() {
    String sql = "SELECT '$1', \"$2\" -- $3\n, /* $4 */ $5 FROM t WHERE s = 'it''s $6'";
    Placeholders p = Placeholders.rewrite(sql);
    assertThat(p.sql()).isEqualTo(sql.replace("$5", "?"));
    assertThat(p.order()).containsExactly(5);
    assertThat(p.count()).isEqualTo(5);
  }

  @Test
  void unterminatedQuotesAndCommentsRunToTheEnd() {
    assertThat(Placeholders.rewrite("SELECT 'abc $1").sql()).isEqualTo("SELECT 'abc $1");
    assertThat(Placeholders.rewrite("SELECT 1 -- $1").count()).isZero();
    assertThat(Placeholders.rewrite("SELECT 1 /* $1").count()).isZero();
    assertThat(Placeholders.rewrite("SELECT 1 /* $1 */ + $1").count()).isEqualTo(1);
  }

  @Test
  void aLoneDollarSignAndQuestionMarksPassThrough() {
    Placeholders p = Placeholders.rewrite("SELECT '$' || $x, ?");
    assertThat(p.sql()).isEqualTo("SELECT '$' || $x, ?");
    assertThat(p.count()).isZero();
  }

  @Test
  void parameterNumbersMustBeInRange() {
    assertThatThrownBy(() -> Placeholders.rewrite("SELECT $0")).isInstanceOf(PgException.class);
    assertThatThrownBy(() -> Placeholders.rewrite("SELECT $99999999999"))
        .isInstanceOf(PgException.class)
        .hasMessageContaining("no parameter");
  }

  // ---- types ----

  @Test
  void typesMapToPostgresOidsAndLengths() {
    assertThat(PgTypes.oid(SqlType.INT)).isEqualTo(20);
    assertThat(PgTypes.oid(SqlType.DOUBLE)).isEqualTo(701);
    assertThat(PgTypes.oid(SqlType.BOOL)).isEqualTo(16);
    assertThat(PgTypes.oid(SqlType.TEXT)).isEqualTo(25);
    assertThat(PgTypes.oid(SqlType.UNKNOWN)).isEqualTo(25);
    assertThat(PgTypes.length(SqlType.INT)).isEqualTo(8);
    assertThat(PgTypes.length(SqlType.DOUBLE)).isEqualTo(8);
    assertThat(PgTypes.length(SqlType.BOOL)).isEqualTo(1);
    assertThat(PgTypes.length(SqlType.TEXT)).isEqualTo(-1);
    assertThat(PgTypes.length(SqlType.UNKNOWN)).isEqualTo(-1);
  }

  private static String text(Object value) {
    return new String(PgTypes.encode(value, PgTypes.TEXT_FORMAT), StandardCharsets.UTF_8);
  }

  @Test
  void valuesAreWrittenInTextFormat() {
    assertThat(text(42L)).isEqualTo("42");
    assertThat(text(true)).isEqualTo("t");
    assertThat(text(false)).isEqualTo("f");
    assertThat(text(1.5)).isEqualTo("1.5");
    assertThat(text(Double.NaN)).isEqualTo("NaN");
    assertThat(text(Double.POSITIVE_INFINITY)).isEqualTo("Infinity");
    assertThat(text(Double.NEGATIVE_INFINITY)).isEqualTo("-Infinity");
    assertThat(text("héllo")).isEqualTo("héllo");
  }

  @Test
  void valuesAreWrittenInBinaryFormat() {
    assertThat(ByteBuffer.wrap(PgTypes.encode(-5L, 1)).getLong()).isEqualTo(-5L);
    assertThat(ByteBuffer.wrap(PgTypes.encode(2.5, 1)).getDouble()).isEqualTo(2.5);
    assertThat(PgTypes.encode(true, 1)).containsExactly(1);
    assertThat(PgTypes.encode(false, 1)).containsExactly(0);
    assertThat(PgTypes.encode("ab", 1)).containsExactly('a', 'b');
  }

  private static Object text(String value, int oid) {
    return PgTypes.decode(value.getBytes(StandardCharsets.UTF_8), oid, 0);
  }

  @Test
  void textParametersAreConvertedByTheirDeclaredType() {
    assertThat(text("12", 20)).isEqualTo(12L);
    assertThat(text(" 12 ", 21)).isEqualTo(12L);
    assertThat(text("12", 23)).isEqualTo(12L);
    assertThat(text("1.5", 701)).isEqualTo(1.5);
    assertThat(text("1.5", 700)).isEqualTo(1.5);
    assertThat(text("2.25", 1700)).isEqualTo(2.25);
    assertThat(text("t", 16)).isEqualTo(true);
    assertThat(text("FALSE", 16)).isEqualTo(false);
    assertThat(text("yes", 16)).isEqualTo(true);
    assertThat(text("off", 16)).isEqualTo(false);
    assertThat(text("12", 0)).isEqualTo("12");
    assertThat(text("12", 25)).isEqualTo("12");
    assertThat(text("12", 1043)).isEqualTo("12");
  }

  @Test
  void badTextParametersAreInvalidTextErrors() {
    for (int oid : new int[] {20, 701, 16}) {
      assertThatThrownBy(() -> text("zz", oid))
          .isInstanceOfSatisfying(PgException.class, e -> assertThat(e.state()).isEqualTo("22P02"));
    }
  }

  private static Object binary(byte[] bytes, int oid) {
    return PgTypes.decode(bytes, oid, 1);
  }

  @Test
  void binaryParametersAreConvertedByTheirDeclaredType() {
    assertThat(binary(ByteBuffer.allocate(2).putShort((short) -3).array(), 21)).isEqualTo(-3L);
    assertThat(binary(ByteBuffer.allocate(4).putInt(70000).array(), 23)).isEqualTo(70000L);
    assertThat(binary(ByteBuffer.allocate(8).putLong(1L << 40).array(), 20)).isEqualTo(1L << 40);
    assertThat(binary(ByteBuffer.allocate(4).putFloat(0.5f).array(), 700)).isEqualTo(0.5);
    assertThat(binary(ByteBuffer.allocate(8).putDouble(0.1).array(), 701)).isEqualTo(0.1);
    assertThat(binary(new byte[] {1}, 16)).isEqualTo(true);
    assertThat(binary(new byte[] {0}, 16)).isEqualTo(false);
    assertThat(binary("hi".getBytes(StandardCharsets.UTF_8), 25)).isEqualTo("hi");
    assertThat(binary("hi".getBytes(StandardCharsets.UTF_8), 0)).isEqualTo("hi");
  }

  @Test
  void binaryParametersOfTheWrongSizeOrTypeAreRefused() {
    assertThatThrownBy(() -> binary(new byte[3], 20))
        .isInstanceOfSatisfying(PgException.class, e -> assertThat(e.state()).isEqualTo("08P01"));
    assertThatThrownBy(() -> binary(new byte[8], 1700))
        .isInstanceOfSatisfying(PgException.class, e -> assertThat(e.state()).isEqualTo("0A000"));
  }

  // ---- errors ----

  @Test
  void exceptionsMapToStates() {
    assertThat(
            PgException.of(new SqlSyntaxException("x", new dev.tinybase.sql.Position(1, 1)))
                .state())
        .isEqualTo("42601");
    assertThat(PgException.of(new ConstraintViolationException("x")).state()).isEqualTo("23000");
    assertThat(PgException.of(new SqlExecutionException("x")).state()).isEqualTo("42000");
    assertThat(PgException.of(new StorageException("x")).state()).isEqualTo("58030");
    assertThat(PgException.of(new IllegalStateException("x")).state()).isEqualTo("XX000");
    PgException own = new PgException("12345", "x");
    assertThat(PgException.of(own)).isSameAs(own);
    assertThat(own.fatal()).isFalse();
    assertThat(PgException.violation("x").fatal()).isTrue();
  }

  // ---- reading and writing ----

  @Test
  void bufAndReaderRoundTrip() {
    Buf buf =
        new Buf()
            .byteValue(7)
            .int16(-2)
            .int32(123456)
            .int64(1L << 40)
            .cstr("ü")
            .bytes(new byte[] {9});
    for (int i = 0; i < 100; i++) {
      buf.byteValue(i);
    }
    byte[] bytes = new byte[buf.size()];
    System.arraycopy(buf.array(), 0, bytes, 0, bytes.length);
    Reader reader = new Reader(bytes);
    assertThat(reader.byteValue()).isEqualTo(7);
    assertThat(reader.int16()).isEqualTo(-2);
    assertThat(reader.int32()).isEqualTo(123456);
    assertThat(reader.int32()).isEqualTo(256);
    assertThat(reader.int32()).isZero();
    assertThat(reader.cstr()).isEqualTo("ü");
    assertThat(reader.bytes(1)).containsExactly(9);
    assertThat(reader.atEnd()).isFalse();
    assertThatThrownBy(reader::finish).isInstanceOf(PgException.class);
    assertThatThrownBy(() -> reader.bytes(1000)).isInstanceOf(PgException.class);
    assertThatThrownBy(() -> reader.bytes(-1)).isInstanceOf(PgException.class);
  }

  // ---- command line ----

  @Test
  void commandLineArgumentsAreParsed() {
    Main.Options defaults = Main.parse(new String[] {"db.tbdb"});
    assertThat(defaults.file()).isEqualTo(Path.of("db.tbdb"));
    assertThat(defaults.host()).isEqualTo("127.0.0.1");
    assertThat(defaults.port()).isEqualTo(5432);
    Main.Options custom = Main.parse(new String[] {"db", "--port", "6000", "--host", "0.0.0.0"});
    assertThat(custom.port()).isEqualTo(6000);
    assertThat(custom.host()).isEqualTo("0.0.0.0");
    assertThat(Main.parse(new String[] {"db", "--port", "0"}).port()).isZero();
  }

  @Test
  void badCommandLinesAreRejected() {
    assertThat(Main.parse(new String[0])).isNull();
    assertThat(Main.parse(new String[] {"--port", "1"})).isNull();
    assertThat(Main.parse(new String[] {"db", "--port"})).isNull();
    assertThat(Main.parse(new String[] {"db", "--port", "x"})).isNull();
    assertThat(Main.parse(new String[] {"db", "--port", "70000"})).isNull();
    assertThat(Main.parse(new String[] {"db", "--bogus", "1"})).isNull();
  }

  @Test
  void theStartupMessageNamesTheAddressAndWarnsAboutAuthentication() {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    Main.announce(new PrintStream(bytes, true, StandardCharsets.UTF_8), "127.0.0.1", 5433);
    assertThat(bytes.toString(StandardCharsets.UTF_8))
        .contains("127.0.0.1:5433")
        .contains("no authentication")
        .contains("psql -h 127.0.0.1 -p 5433");
  }
}
