package dev.tinybase.cli;

import dev.tinybase.api.Database;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.TableSchema;
import dev.tinybase.sql.exec.Result;
import java.io.PrintStream;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The command interpreter behind the CLI: feed it lines and it runs SQL statements, which end with
 * a semicolon and may span lines, and dot commands such as {@code .tables}. It knows nothing about
 * terminals, so it can be tested with plain strings.
 */
final class Shell {

  static final String PROMPT = "tinybase> ";
  static final String CONTINUATION = "     ...> ";

  private static final Pattern LEADING_COMMENTS =
      Pattern.compile("^(\\s|--[^\\n]*(\\n|$)|/\\*.*?\\*/)*", Pattern.DOTALL);
  private static final String HELP =
      """
      .help            show this text
      .tables          list the tables
      .schema [name]   show the SQL that creates a table or index (default: all)
      .timer on|off    print the run time of every statement
      .quit            leave (also .exit or end of input)
      End statements with ';'. They may span several lines.""";

  private final Database db;
  private final PrintStream out;
  private final PrintStream err;
  private final StringBuilder pending = new StringBuilder();
  private boolean timer;
  private boolean failed;

  Shell(Database db, PrintStream out, PrintStream err) {
    this.db = db;
    this.out = out;
    this.err = err;
  }

  /** The prompt to show before the next line. */
  String prompt() {
    return pending.isEmpty() ? PROMPT : CONTINUATION;
  }

  /** Whether any statement or command has failed so far. */
  boolean failed() {
    return failed;
  }

  /** Drops a half-typed statement, for Ctrl-C. */
  void cancelInput() {
    pending.setLength(0);
  }

  /** Handles one line of input. Returns false when the user asked to quit. */
  boolean feed(String line) {
    if (pending.isEmpty() && line.stripLeading().startsWith(".")) {
      return command(line.strip());
    }
    pending.append(line).append('\n');
    SqlSplitter.Split split = SqlSplitter.split(pending.toString());
    pending.setLength(0);
    pending.append(split.rest());
    for (String sql : split.statements()) {
      run(sql);
    }
    return true;
  }

  /** Runs a statement left without a closing semicolon at the end of the input. */
  void finish() {
    String sql = pending.toString().strip();
    pending.setLength(0);
    if (!sql.isEmpty()) {
      run(sql);
    }
  }

  private void run(String sql) {
    long start = System.nanoTime();
    try {
      print(sql, db.execute(sql));
    } catch (RuntimeException e) {
      error(e.getMessage());
      return;
    }
    if (timer) {
      out.printf(Locale.ROOT, "Time: %.3f ms%n", (System.nanoTime() - start) / 1e6);
    }
  }

  private void print(String sql, Result result) {
    String verb = firstWord(sql);
    if (verb.equals("EXPLAIN")) {
      result.rows().forEach(row -> out.println(row[0]));
    } else if (!result.columns().isEmpty()) {
      ResultPrinter.table(result).forEach(out::println);
    } else if (verb.equals("INSERT") || verb.equals("UPDATE") || verb.equals("DELETE")) {
      out.println(
          result.affected() + (result.affected() == 1 ? " row affected" : " rows affected"));
    } else {
      out.println("OK");
    }
  }

  private static String firstWord(String sql) {
    Matcher comments = LEADING_COMMENTS.matcher(sql);
    String body = comments.lookingAt() ? sql.substring(comments.end()) : sql;
    int end = 0;
    while (end < body.length() && Character.isLetter(body.charAt(end))) {
      end++;
    }
    return body.substring(0, end).toUpperCase(Locale.ROOT);
  }

  private boolean command(String line) {
    String[] words = line.split("\\s+");
    switch (words[0]) {
      case ".quit", ".exit" -> {
        return false;
      }
      case ".help" -> out.println(HELP);
      case ".tables" -> tables();
      case ".schema" -> schema(words.length > 1 ? words[1] : null);
      case ".timer" -> timer(words.length > 1 ? words[1] : "");
      default -> error("unknown command " + words[0] + "; try .help");
    }
    return true;
  }

  private void tables() {
    db.tables().stream().map(TableSchema::name).sorted().forEach(out::println);
  }

  private void schema(String name) {
    List<TableSchema> tables =
        db.tables().stream().sorted(Comparator.comparing(TableSchema::name)).toList();
    List<IndexSchema> indexes =
        db.indexes().stream().sorted(Comparator.comparing(IndexSchema::name)).toList();
    boolean found = false;
    for (TableSchema table : tables) {
      if (name == null || name.equals(table.name())) {
        out.println(SchemaPrinter.table(table));
        found = true;
      }
      for (IndexSchema index : indexes) {
        if (index.table().equals(table.name())
            && (name == null || name.equals(table.name()) || name.equals(index.name()))) {
          out.println(SchemaPrinter.index(index, table));
          found = true;
        }
      }
    }
    if (!found) {
      error("no such table or index: " + name);
    }
  }

  private void timer(String setting) {
    switch (setting) {
      case "on" -> timer = true;
      case "off" -> timer = false;
      default -> error("usage: .timer on|off");
    }
  }

  private void error(String message) {
    failed = true;
    err.println("Error: " + message);
  }
}
