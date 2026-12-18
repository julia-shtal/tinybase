package dev.tinybase.pg;

import java.util.ArrayList;
import java.util.List;

/**
 * PostgreSQL numbers its parameters {@code $1}, {@code $2}, ... and may use one twice or out of
 * order; TinyBase has {@code ?} marks that are numbered by their position. {@link #rewrite} turns
 * the first form into the second and records which {@code $n} each {@code ?} stands for.
 *
 * @param sql the statement with {@code ?} marks
 * @param order for each {@code ?}, the number {@code n} of the {@code $n} it replaced
 * @param count the number of parameters the client has to supply: the highest {@code n}
 */
record Placeholders(String sql, int[] order, int count) {

  static Placeholders rewrite(String sql) {
    StringBuilder out = new StringBuilder(sql.length());
    List<Integer> order = new ArrayList<>();
    int count = 0;
    int i = 0;
    while (i < sql.length()) {
      char c = sql.charAt(i);
      if (c == '\'' || c == '"') {
        int end = closingQuote(sql, i);
        out.append(sql, i, end);
        i = end;
      } else if (c == '-' && sql.startsWith("--", i)) {
        int end = sql.indexOf('\n', i);
        end = end < 0 ? sql.length() : end;
        out.append(sql, i, end);
        i = end;
      } else if (c == '/' && sql.startsWith("/*", i)) {
        int end = sql.indexOf("*/", i + 2);
        end = end < 0 ? sql.length() : end + 2;
        out.append(sql, i, end);
        i = end;
      } else if (c == '$' && i + 1 < sql.length() && Character.isDigit(sql.charAt(i + 1))) {
        int end = i + 1;
        while (end < sql.length() && Character.isDigit(sql.charAt(end))) {
          end++;
        }
        int number = number(sql.substring(i + 1, end));
        order.add(number);
        count = Math.max(count, number);
        out.append('?');
        i = end;
      } else {
        out.append(c);
        i++;
      }
    }
    return new Placeholders(
        out.toString(), order.stream().mapToInt(Integer::intValue).toArray(), count);
  }

  private static int number(String digits) {
    try {
      int number = Integer.parseInt(digits);
      if (number >= 1 && number <= Short.MAX_VALUE) {
        return number;
      }
    } catch (NumberFormatException e) {
      // falls through to the error below
    }
    throw new PgException(PgException.SYNTAX_ERROR, "there is no parameter $" + digits);
  }

  /** The index after the quote that closes the one at {@code start}; a doubled quote is escaped. */
  private static int closingQuote(String sql, int start) {
    char quote = sql.charAt(start);
    int i = start + 1;
    while (i < sql.length()) {
      if (sql.charAt(i) == quote) {
        if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
          i += 2;
          continue;
        }
        return i + 1;
      }
      i++;
    }
    return sql.length();
  }

  /** The values for the engine's {@code ?} marks, picked from the client's values by number. */
  Object[] arrange(Object[] supplied) {
    Object[] values = new Object[order.length];
    for (int i = 0; i < order.length; i++) {
      values[i] = supplied[order[i] - 1];
    }
    return values;
  }
}
