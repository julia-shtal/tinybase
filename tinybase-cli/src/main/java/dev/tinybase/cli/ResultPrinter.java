package dev.tinybase.cli;

import dev.tinybase.sql.exec.Result;
import java.util.ArrayList;
import java.util.List;

/** Formats query results as aligned text tables. */
final class ResultPrinter {

  private ResultPrinter() {}

  /** One line per element: header, rule, rows and a row count. Numbers are right-aligned. */
  static List<String> table(Result result) {
    int columns = result.columns().size();
    int[] width = new int[columns];
    List<String[]> cells = new ArrayList<>();
    for (int c = 0; c < columns; c++) {
      width[c] = result.columns().get(c).length();
    }
    for (Object[] row : result.rows()) {
      String[] text = new String[columns];
      for (int c = 0; c < columns; c++) {
        text[c] = text(row[c]);
        width[c] = Math.max(width[c], text[c].length());
      }
      cells.add(text);
    }
    List<String> lines = new ArrayList<>();
    lines.add(line(result.columns().toArray(String[]::new), width, null));
    StringBuilder rule = new StringBuilder();
    for (int c = 0; c < columns; c++) {
      rule.append(c == 0 ? "" : "-+-").append("-".repeat(width[c]));
    }
    lines.add(rule.toString());
    for (int r = 0; r < cells.size(); r++) {
      lines.add(line(cells.get(r), width, result.rows().get(r)));
    }
    int n = result.rows().size();
    lines.add("(" + n + (n == 1 ? " row)" : " rows)"));
    return lines;
  }

  private static String line(String[] text, int[] width, Object[] values) {
    StringBuilder out = new StringBuilder();
    for (int c = 0; c < text.length; c++) {
      if (c > 0) {
        out.append(" | ");
      }
      boolean right = values != null && (values[c] instanceof Long || values[c] instanceof Double);
      String pad = " ".repeat(width[c] - text[c].length());
      out.append(right ? pad + text[c] : text[c] + pad);
    }
    return out.toString().stripTrailing();
  }

  private static String text(Object value) {
    return value == null ? "NULL" : value.toString();
  }
}
