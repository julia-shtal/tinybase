package dev.tinybase.it;

import dev.tinybase.sql.catalog.SqlType;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * Generates random schemas, rows and statements from the subset of SQL that TinyBase and SQLite
 * treat identically. Expressions are typed, so every generated statement binds. Values are chosen
 * to avoid known, intended differences: integer overflow, floating-point sums whose result depends
 * on the order of addition, and NULL for NOT NULL columns in UPDATE.
 */
final class RandomSql {

  record Col(String name, SqlType type, boolean notNull, boolean key) {}

  record Table(String name, List<Col> cols, List<String> primaryKey) {}

  record Source(String alias, Table table) {}

  private static final double[] DOUBLES = {-1.5, 0.0, 0.5, 2.25, 3.0, 10.5};
  private static final String[] TEXTS = {"", "a", "ab", "abc", "B", "x%", "a_b", "zz", "é", "éa"};
  private static final String[] PATTERNS = {"a%", "%b", "_", "%", "a_c", "%é%", "", "ab", "%a%"};
  private static final String[] COMPARISONS = {"=", "<>", "<", "<=", ">", ">="};
  private static final SqlType[] TYPES = {SqlType.INT, SqlType.DOUBLE, SqlType.TEXT, SqlType.BOOL};

  private final Random random;
  private List<Source> scope = List.of();

  RandomSql(Random random) {
    this.random = random;
  }

  // ---- schema and data ----

  Table table(String name) {
    int columns = 2 + random.nextInt(4);
    List<String> primaryKey = new ArrayList<>();
    int keyColumns = random.nextInt(3) == 0 ? 0 : random.nextInt(4) == 0 ? 2 : 1;
    boolean unique = random.nextInt(5) == 0;
    List<Col> cols = new ArrayList<>();
    for (int i = 0; i < columns; i++) {
      SqlType type = i == 0 ? SqlType.INT : TYPES[random.nextInt(TYPES.length)];
      boolean key = i < keyColumns;
      boolean isUnique = unique && i == columns - 1 && !key;
      if (key) {
        primaryKey.add("c" + i);
      }
      cols.add(new Col("c" + i, type, key || random.nextInt(4) == 0, key || isUnique));
    }
    return new Table(name, cols, primaryKey);
  }

  /** CREATE TABLE in the type names of TinyBase or of SQLite. */
  String createTable(Table table, boolean sqlite) {
    List<String> parts = new ArrayList<>();
    for (Col col : table.cols()) {
      StringBuilder sb =
          new StringBuilder(col.name()).append(' ').append(typeName(col.type(), sqlite));
      if (col.notNull()) {
        sb.append(" NOT NULL");
      }
      if (col.key() && !table.primaryKey().contains(col.name())) {
        sb.append(" UNIQUE");
      }
      parts.add(sb.toString());
    }
    if (!table.primaryKey().isEmpty()) {
      parts.add("PRIMARY KEY (" + String.join(", ", table.primaryKey()) + ")");
    }
    return "CREATE TABLE " + table.name() + " (" + String.join(", ", parts) + ")";
  }

  private static String typeName(SqlType type, boolean sqlite) {
    return switch (type) {
      case INT -> sqlite ? "BIGINT" : "INT";
      case DOUBLE -> sqlite ? "REAL" : "DOUBLE";
      case TEXT -> "TEXT";
      case BOOL -> sqlite ? "INTEGER" : "BOOL";
      case UNKNOWN -> throw new IllegalStateException();
    };
  }

  String createIndex(Table table, int number) {
    List<String> columns = new ArrayList<>();
    for (Col col : table.cols()) {
      if (random.nextInt(3) == 0) {
        columns.add(col.name());
      }
    }
    if (columns.isEmpty()) {
      columns.add(table.cols().get(random.nextInt(table.cols().size())).name());
    }
    return "CREATE INDEX "
        + table.name()
        + "_i"
        + number
        + " ON "
        + table.name()
        + " ("
        + String.join(", ", columns)
        + ")";
  }

  String insert(Table table) {
    List<String> values = new ArrayList<>();
    for (Col col : table.cols()) {
      boolean nullable = !col.notNull() || random.nextInt(25) == 0;
      if (nullable && random.nextInt(5) == 0) {
        values.add("NULL");
      } else if (col.key() && col.type() == SqlType.INT) {
        values.add(Integer.toString(random.nextInt(9)));
      } else {
        values.add(literal(col.type()));
      }
    }
    return "INSERT INTO " + table.name() + " VALUES (" + String.join(", ", values) + ")";
  }

  String delete(Table table) {
    scope = List.of(new Source(table.name(), table));
    return "DELETE FROM " + table.name() + " WHERE " + bool(2);
  }

  /** An UPDATE, or null if the table has no column that may be assigned freely. */
  String update(Table table) {
    scope = List.of(new Source(table.name(), table));
    List<String> assignments = new ArrayList<>();
    for (Col col : table.cols()) {
      if (random.nextInt(3) != 0) {
        continue;
      }
      if (col.key()) {
        if (col.type() == SqlType.INT) {
          assignments.add(col.name() + " = " + random.nextInt(9));
        }
      } else {
        assignments.add(col.name() + " = " + assignable(col.type()));
      }
    }
    if (assignments.isEmpty()) {
      return null;
    }
    String where = random.nextInt(6) == 0 ? "" : " WHERE " + bool(2);
    return "UPDATE " + table.name() + " SET " + String.join(", ", assignments) + where;
  }

  private String assignable(SqlType type) {
    return type == SqlType.DOUBLE && random.nextBoolean() ? numeric(2) : expr(type, 2);
  }

  // ---- queries ----

  /** A SELECT whose result order is fully determined. */
  String select(List<Table> tables) {
    int kind = random.nextInt(10);
    scope = sources(tables, kind < 3 ? 2 + random.nextInt(3) : 1);
    String from = fromClause();
    return kind >= 3 && kind < 6 ? aggregateQuery(from) : plainQuery(from);
  }

  private List<Source> sources(List<Table> tables, int count) {
    List<Source> sources = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      Table table = tables.get(random.nextInt(tables.size()));
      sources.add(new Source(count == 1 ? table.name() : String.valueOf((char) ('a' + i)), table));
    }
    return sources;
  }

  private String fromClause() {
    Source first = scope.get(0);
    StringBuilder sb = new StringBuilder(" FROM ").append(first.table().name());
    if (scope.size() > 1) {
      sb.append(' ').append(first.alias());
    }
    List<Source> all = scope;
    for (int i = 1; i < all.size(); i++) {
      scope = all.subList(0, i + 1);
      sb.append(random.nextInt(3) == 0 ? " LEFT JOIN " : " JOIN ")
          .append(all.get(i).table().name())
          .append(' ')
          .append(all.get(i).alias())
          .append(" ON ")
          .append(joinCondition(all.get(i)));
    }
    scope = all;
    return sb.toString();
  }

  private String joinCondition(Source right) {
    List<String> pairs = new ArrayList<>();
    for (Source left : scope) {
      if (left == right) {
        continue;
      }
      for (Col l : left.table().cols()) {
        for (Col r : right.table().cols()) {
          if (l.type() == r.type() && l.type() != SqlType.BOOL) {
            pairs.add(left.alias() + "." + l.name() + " = " + right.alias() + "." + r.name());
          }
        }
      }
    }
    if (pairs.isEmpty() || random.nextInt(4) == 0) {
      return bool(2);
    }
    return pairs.get(random.nextInt(pairs.size()));
  }

  private String plainQuery(String from) {
    int outputs = 1 + random.nextInt(3);
    List<String> items = new ArrayList<>();
    for (int i = 0; i < outputs; i++) {
      items.add(expr(TYPES[random.nextInt(TYPES.length)], 2));
    }
    boolean distinct = random.nextInt(5) == 0;
    StringBuilder sb = new StringBuilder("SELECT ");
    if (distinct) {
      sb.append("DISTINCT ");
    }
    sb.append(String.join(", ", items)).append(from);
    if (random.nextInt(5) != 0) {
      sb.append(" WHERE ").append(bool(3));
    }
    List<String> order = new ArrayList<>();
    if (!distinct && random.nextInt(3) == 0) {
      order.add(expr(SqlType.INT, 1) + direction());
    }
    for (int i = 1; i <= outputs; i++) {
      order.add(i + direction());
    }
    sb.append(" ORDER BY ").append(String.join(", ", order));
    return sb.append(limit()).toString();
  }

  private String aggregateQuery(String from) {
    List<String> keys = new ArrayList<>();
    int keyCount = random.nextInt(3);
    for (int i = 0; i < keyCount; i++) {
      keys.add(random.nextInt(4) == 0 ? "(" + expr(SqlType.INT, 1) + " + 1)" : column(null));
    }
    List<String> items = new ArrayList<>(keys);
    int aggregates = 1 + random.nextInt(3);
    for (int i = 0; i < aggregates; i++) {
      items.add(aggregate());
    }
    StringBuilder sb = new StringBuilder("SELECT ").append(String.join(", ", items)).append(from);
    if (random.nextInt(3) == 0) {
      sb.append(" WHERE ").append(bool(2));
    }
    if (!keys.isEmpty()) {
      sb.append(" GROUP BY ").append(String.join(", ", keys));
    }
    if (random.nextInt(3) == 0) {
      sb.append(" HAVING ").append(having());
    }
    List<String> order = new ArrayList<>();
    for (int i = 1; i <= items.size(); i++) {
      order.add(i + direction());
    }
    sb.append(" ORDER BY ").append(String.join(", ", order));
    return sb.append(limit()).toString();
  }

  private String aggregate() {
    return switch (random.nextInt(7)) {
      case 0 -> "COUNT(*)";
      case 1 -> "COUNT(" + expr(TYPES[random.nextInt(TYPES.length)], 1) + ")";
      case 2 -> "COUNT(DISTINCT " + expr(TYPES[random.nextInt(TYPES.length)], 1) + ")";
      case 3 -> "SUM(" + (random.nextInt(4) == 0 ? "DISTINCT " : "") + numeric(1) + ")";
      case 4 -> "AVG(" + numeric(1) + ")";
      case 5 -> "MIN(" + expr(TYPES[random.nextInt(TYPES.length)], 1) + ")";
      default -> "MAX(" + expr(TYPES[random.nextInt(TYPES.length)], 1) + ")";
    };
  }

  private String having() {
    String first =
        switch (random.nextInt(4)) {
          case 0 -> "COUNT(*) " + comparison() + " " + random.nextInt(5);
          case 1 -> "SUM(" + numeric(1) + ") " + comparison() + " " + random.nextInt(10);
          case 2 -> "MAX(" + numeric(1) + ") IS NOT NULL";
          default -> "MIN(" + expr(SqlType.TEXT, 0) + ") " + comparison() + " " + text();
        };
    return random.nextInt(4) == 0 ? first + " AND COUNT(*) >= 1" : first;
  }

  private String limit() {
    if (random.nextInt(4) != 0) {
      return "";
    }
    return " LIMIT "
        + random.nextInt(8)
        + (random.nextBoolean() ? " OFFSET " + random.nextInt(5) : "");
  }

  private String direction() {
    return random.nextBoolean() ? "" : " DESC";
  }

  // ---- expressions ----

  private String expr(SqlType type, int depth) {
    return switch (type) {
      case INT -> intExpr(depth);
      case DOUBLE -> doubleExpr(depth);
      case TEXT -> random.nextInt(3) == 0 ? text() : columnOrLiteral(SqlType.TEXT);
      case BOOL -> bool(depth);
      case UNKNOWN -> throw new IllegalStateException();
    };
  }

  private String numeric(int depth) {
    return random.nextBoolean() ? intExpr(depth) : doubleExpr(depth);
  }

  private String intExpr(int depth) {
    if (depth <= 0 || random.nextInt(3) == 0) {
      return columnOrLiteral(SqlType.INT);
    }
    if (random.nextInt(8) == 0) {
      return "(- " + intExpr(depth - 1) + ")";
    }
    String[] ops = {"+", "-", "*", "/", "%"};
    return "("
        + intExpr(depth - 1)
        + " "
        + ops[random.nextInt(ops.length)]
        + " "
        + intExpr(depth - 1)
        + ")";
  }

  private String doubleExpr(int depth) {
    if (depth <= 0 || random.nextInt(3) == 0) {
      return columnOrLiteral(SqlType.DOUBLE);
    }
    String[] ops = {"+", "-", "*", "/", "%"};
    String op = ops[random.nextInt(ops.length)];
    String doubled = doubleExpr(depth - 1);
    String other = random.nextBoolean() ? doubleExpr(depth - 1) : intExpr(depth - 1);
    return random.nextBoolean()
        ? "(" + doubled + " " + op + " " + other + ")"
        : "(" + other + " " + op + " " + doubled + ")";
  }

  private String bool(int depth) {
    if (depth <= 0) {
      return random.nextBoolean() ? columnOrLiteral(SqlType.BOOL) : comparisonOf(0);
    }
    return switch (random.nextInt(12)) {
      case 0 -> "(" + bool(depth - 1) + " AND " + bool(depth - 1) + ")";
      case 1 -> "(" + bool(depth - 1) + " OR " + bool(depth - 1) + ")";
      case 2 -> "(NOT " + bool(depth - 1) + ")";
      case 3 ->
          "("
              + expr(TYPES[random.nextInt(TYPES.length)], depth - 1)
              + " IS "
              + (random.nextBoolean() ? "" : "NOT ")
              + "NULL)";
      case 4 ->
          "("
              + expr(SqlType.TEXT, 0)
              + (random.nextBoolean() ? " LIKE " : " NOT LIKE ")
              + "'"
              + PATTERNS[random.nextInt(PATTERNS.length)]
              + "')";
      case 5 -> inList(depth);
      case 6 -> between(depth);
      case 7, 8, 9 -> indexable();
      default -> comparisonOf(depth - 1);
    };
  }

  /** A column compared with a literal or, sometimes, with a column of another source. */
  private String indexable() {
    SqlType type = TYPES[random.nextInt(TYPES.length)];
    String column = column(type);
    if (column == null) {
      return "(" + literal(type) + " " + comparison() + " " + literal(type) + ")";
    }
    String other = type != SqlType.BOOL && random.nextInt(4) == 0 ? column(type) : null;
    String value = other != null ? other : literal(type);
    String op = type == SqlType.BOOL ? (random.nextBoolean() ? "=" : "<>") : comparison();
    return random.nextBoolean()
        ? "(" + column + " " + op + " " + value + ")"
        : "(" + value + " " + op + " " + column + ")";
  }

  private String comparisonOf(int depth) {
    return switch (random.nextInt(4)) {
      case 0 ->
          "(" + expr(SqlType.TEXT, 0) + " " + comparison() + " " + expr(SqlType.TEXT, 0) + ")";
      case 1 ->
          "("
              + columnOrLiteral(SqlType.BOOL)
              + " "
              + (random.nextBoolean() ? "=" : "<>")
              + " "
              + columnOrLiteral(SqlType.BOOL)
              + ")";
      default -> "(" + numeric(depth) + " " + comparison() + " " + numeric(depth) + ")";
    };
  }

  private String inList(int depth) {
    boolean text = random.nextBoolean();
    List<String> items = new ArrayList<>();
    int count = 1 + random.nextInt(4);
    for (int i = 0; i < count; i++) {
      items.add(
          random.nextInt(8) == 0
              ? "NULL"
              : text
                  ? text()
                  : random.nextBoolean() ? literal(SqlType.INT) : literal(SqlType.DOUBLE));
    }
    String value = text ? expr(SqlType.TEXT, 0) : numeric(depth - 1);
    return "("
        + value
        + (random.nextBoolean() ? " IN (" : " NOT IN (")
        + String.join(", ", items)
        + "))";
  }

  private String between(int depth) {
    boolean text = random.nextInt(3) == 0;
    String value = text ? expr(SqlType.TEXT, 0) : numeric(depth - 1);
    String low = text ? text() : numeric(0);
    String high = text ? text() : numeric(0);
    return "("
        + value
        + (random.nextBoolean() ? " BETWEEN " : " NOT BETWEEN ")
        + low
        + " AND "
        + high
        + ")";
  }

  private String comparison() {
    return COMPARISONS[random.nextInt(COMPARISONS.length)];
  }

  // ---- leaves ----

  private String columnOrLiteral(SqlType type) {
    String column = random.nextInt(5) == 0 ? null : column(type);
    return column != null ? column : literal(type);
  }

  /** A random column of the scope with the given type (any type if null), or null if none. */
  private String column(SqlType type) {
    List<String> candidates = new ArrayList<>();
    for (Source source : scope) {
      for (Col col : source.table().cols()) {
        if (type == null || col.type() == type) {
          candidates.add(source.alias() + "." + col.name());
        }
      }
    }
    return candidates.isEmpty() ? null : candidates.get(random.nextInt(candidates.size()));
  }

  private String literal(SqlType type) {
    return switch (type) {
      case INT -> Integer.toString(random.nextInt(26) - 5);
      case DOUBLE -> Double.toString(DOUBLES[random.nextInt(DOUBLES.length)]);
      case TEXT -> text();
      case BOOL -> random.nextBoolean() ? "TRUE" : "FALSE";
      case UNKNOWN -> "NULL";
    };
  }

  private String text() {
    return "'" + TEXTS[random.nextInt(TEXTS.length)] + "'";
  }

  /** Lists every table for a full dump of its content. */
  static String dump(Table table) {
    String columns = table.cols().stream().map(Col::name).collect(Collectors.joining(", "));
    String order =
        java.util.stream.IntStream.rangeClosed(1, table.cols().size())
            .mapToObj(Integer::toString)
            .collect(Collectors.joining(", "));
    return "SELECT " + columns + " FROM " + table.name() + " ORDER BY " + order;
  }
}
