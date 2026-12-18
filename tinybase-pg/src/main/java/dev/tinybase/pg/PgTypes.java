package dev.tinybase.pg;

import dev.tinybase.sql.catalog.SqlType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Maps TinyBase types to PostgreSQL types and converts values in both directions, in the text and
 * the binary format. {@code INT} is {@code int8}, {@code DOUBLE} is {@code float8}, {@code TEXT} is
 * {@code text} and {@code BOOL} is {@code bool}.
 */
final class PgTypes {

  static final int BOOL = 16;
  static final int INT8 = 20;
  static final int INT2 = 21;
  static final int INT4 = 23;
  static final int TEXT = 25;
  static final int FLOAT4 = 700;
  static final int FLOAT8 = 701;
  static final int NUMERIC = 1700;

  static final int TEXT_FORMAT = 0;
  static final int BINARY_FORMAT = 1;

  private PgTypes() {}

  static int oid(SqlType type) {
    return switch (type) {
      case INT -> INT8;
      case DOUBLE -> FLOAT8;
      case BOOL -> BOOL;
      case TEXT, UNKNOWN -> TEXT;
    };
  }

  /** The size of a value in bytes as {@code pg_type.typlen} says, -1 for variable length. */
  static int length(SqlType type) {
    return switch (type) {
      case INT, DOUBLE -> 8;
      case BOOL -> 1;
      case TEXT, UNKNOWN -> -1;
    };
  }

  // ---- values to the client ----

  static byte[] encode(Object value, int format) {
    if (format == BINARY_FORMAT) {
      return switch (value) {
        case Long l -> ByteBuffer.allocate(8).putLong(l).array();
        case Double d -> ByteBuffer.allocate(8).putDouble(d).array();
        case Boolean b -> new byte[] {(byte) (b ? 1 : 0)};
        default -> value.toString().getBytes(StandardCharsets.UTF_8);
      };
    }
    String text =
        switch (value) {
          case Boolean b -> b ? "t" : "f";
          case Double d -> doubleText(d);
          default -> value.toString();
        };
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static String doubleText(double value) {
    if (Double.isNaN(value)) {
      return "NaN";
    }
    if (Double.isInfinite(value)) {
      return value > 0 ? "Infinity" : "-Infinity";
    }
    return Double.toString(value);
  }

  // ---- values from the client ----

  /**
   * Converts a parameter to one of the Java types the engine takes. {@code oid} is the type the
   * client declared when it prepared the statement, 0 if it did not; a parameter without a known
   * type is a string.
   */
  static Object decode(byte[] raw, int oid, int format) {
    try {
      return format == BINARY_FORMAT ? decodeBinary(raw, oid) : decodeText(raw, oid);
    } catch (NumberFormatException e) {
      throw new PgException(
          PgException.INVALID_TEXT, "invalid input for type " + oid + ": " + e.getMessage());
    }
  }

  private static Object decodeText(byte[] raw, int oid) {
    String text = new String(raw, StandardCharsets.UTF_8);
    return switch (oid) {
      case INT2, INT4, INT8 -> Long.parseLong(text.trim());
      case FLOAT4, FLOAT8, NUMERIC -> Double.parseDouble(text.trim());
      case BOOL -> parseBool(text);
      default -> text;
    };
  }

  private static Object decodeBinary(byte[] raw, int oid) {
    ByteBuffer buffer = ByteBuffer.wrap(raw);
    return switch (oid) {
      case INT2 -> (long) expect(raw, 2).getShort();
      case INT4 -> (long) expect(raw, 4).getInt();
      case INT8 -> expect(raw, 8).getLong();
      case FLOAT4 -> (double) expect(raw, 4).getFloat();
      case FLOAT8 -> expect(raw, 8).getDouble();
      case BOOL -> expect(raw, 1).get() != 0;
      case NUMERIC ->
          throw new PgException(
              PgException.FEATURE_NOT_SUPPORTED, "binary numeric parameters are not supported");
      default -> new String(buffer.array(), StandardCharsets.UTF_8);
    };
  }

  private static ByteBuffer expect(byte[] raw, int length) {
    if (raw.length != length) {
      throw new PgException(
          PgException.PROTOCOL_VIOLATION,
          "incorrect binary data format: expected " + length + " bytes, got " + raw.length);
    }
    return ByteBuffer.wrap(raw);
  }

  private static boolean parseBool(String text) {
    return switch (text.trim().toLowerCase(java.util.Locale.ROOT)) {
      case "t", "true", "y", "yes", "on", "1" -> true;
      case "f", "false", "n", "no", "off", "0" -> false;
      default -> throw new NumberFormatException("not a boolean: " + text);
    };
  }
}
