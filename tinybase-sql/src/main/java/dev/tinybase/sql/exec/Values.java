package dev.tinybase.sql.exec;

import dev.tinybase.sql.catalog.SqlType;

/**
 * Runtime values and their rules: {@code Long}, {@code Double}, {@code String}, {@code Boolean} and
 * null for NULL. Numbers compare by value across INT and DOUBLE, text by code point (the same order
 * as UTF-8 bytes) and NULL is below everything when a total order is needed.
 */
final class Values {

  private Values() {}

  /** Compares two non-null values of comparable types. */
  static int compare(Object a, Object b) {
    if (a instanceof Long x && b instanceof Long y) {
      return Long.compare(x, y);
    }
    if (a instanceof Number x && b instanceof Number y) {
      double left = x.doubleValue();
      double right = y.doubleValue();
      return left < right ? -1 : left > right ? 1 : 0;
    }
    if (a instanceof String x && b instanceof String y) {
      return compareText(x, y);
    }
    if (a instanceof Boolean x && b instanceof Boolean y) {
      return Boolean.compare(x, y);
    }
    throw new SqlExecutionException(
        "cannot compare " + a.getClass().getSimpleName() + " with " + b.getClass().getSimpleName());
  }

  /** A total order with NULL first, used by ORDER BY, MIN and MAX. */
  static int compareNullsFirst(Object a, Object b) {
    if (a == null || b == null) {
      return a == b ? 0 : a == null ? -1 : 1;
    }
    return compare(a, b);
  }

  private static int compareText(String a, String b) {
    int i = 0;
    int j = 0;
    while (i < a.length() && j < b.length()) {
      int x = a.codePointAt(i);
      int y = b.codePointAt(j);
      if (x != y) {
        return Integer.compare(x, y);
      }
      i += Character.charCount(x);
      j += Character.charCount(y);
    }
    return Integer.compare(a.length() - i, b.length() - j);
  }

  /** Converts a value to the column type, widening INT to DOUBLE; rejects anything else. */
  static Object coerce(Object value, SqlType type) {
    if (value == null) {
      return null;
    }
    Object normal = normalize(value);
    return switch (type) {
      case INT -> normal instanceof Long ? normal : mismatch(value, type);
      case DOUBLE ->
          normal instanceof Double d
              ? (Object) noNegativeZero(d)
              : normal instanceof Long l ? (Object) (double) l : mismatch(value, type);
      case TEXT -> normal instanceof String ? normal : mismatch(value, type);
      case BOOL -> normal instanceof Boolean ? normal : mismatch(value, type);
      case UNKNOWN -> normal;
    };
  }

  /**
   * Converts a value to the type of an indexed column so that it can be encoded as a key, or
   * returns null if no value of that column can be equal to it (for example 2.5 and an INT column).
   */
  static Object fit(Object value, SqlType type) {
    return switch (type) {
      case INT -> value instanceof Long ? value : null;
      case DOUBLE ->
          value instanceof Double ? value : value instanceof Long l ? (Object) (double) l : null;
      case TEXT -> value instanceof String ? value : null;
      case BOOL -> value instanceof Boolean ? value : null;
      case UNKNOWN -> null;
    };
  }

  /** Turns -0.0 into 0.0 so that equal numbers also hash and encode alike. */
  static double noNegativeZero(double value) {
    return value + 0.0;
  }

  /** Maps the boxed types a caller may pass to the four runtime types. */
  static Object normalize(Object value) {
    return switch (value) {
      case Long l -> l;
      case Integer i -> (long) i;
      case Short s -> (long) s;
      case Byte b -> (long) b;
      case Double d -> d;
      case Float f -> (double) f;
      case String s -> s;
      case Boolean b -> b;
      default ->
          throw new SqlExecutionException(
              "unsupported value of type " + value.getClass().getName());
    };
  }

  private static Object mismatch(Object value, SqlType type) {
    throw new SqlExecutionException(
        "cannot store "
            + value.getClass().getSimpleName()
            + " "
            + value
            + " in a "
            + type
            + " column");
  }

  /** SQL LIKE with {@code %} and {@code _}, case-sensitive, no escape character. */
  static boolean like(String text, String pattern) {
    int t = 0;
    int p = 0;
    int star = -1;
    int mark = 0;
    while (t < text.length()) {
      if (p < pattern.length() && pattern.charAt(p) == '%') {
        star = p++;
        mark = t;
      } else if (p < pattern.length()
          && (pattern.charAt(p) == '_' || pattern.charAt(p) == text.charAt(t))) {
        p++;
        t++;
      } else if (star >= 0) {
        p = star + 1;
        t = ++mark;
      } else {
        return false;
      }
    }
    while (p < pattern.length() && pattern.charAt(p) == '%') {
      p++;
    }
    return p == pattern.length();
  }
}
