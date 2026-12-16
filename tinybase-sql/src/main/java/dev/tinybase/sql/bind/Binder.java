package dev.tinybase.sql.bind;

import dev.tinybase.sql.Position;
import dev.tinybase.sql.SqlBindException;
import dev.tinybase.sql.ast.BinaryOp;
import dev.tinybase.sql.ast.Expr;
import dev.tinybase.sql.ast.Ident;
import dev.tinybase.sql.ast.SqlFormatter;
import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.ast.Statement.ColumnDef;
import dev.tinybase.sql.ast.Statement.ConstraintKind;
import dev.tinybase.sql.ast.Statement.TableConstraint;
import dev.tinybase.sql.ast.Statement.TableRef;
import dev.tinybase.sql.ast.UnaryOp;
import dev.tinybase.sql.bind.BoundStatement.Join;
import dev.tinybase.sql.bind.BoundStatement.Order;
import dev.tinybase.sql.bind.BoundStatement.Output;
import dev.tinybase.sql.bind.BoundStatement.Source;
import dev.tinybase.sql.catalog.Catalog;
import dev.tinybase.sql.catalog.Column;
import dev.tinybase.sql.catalog.IndexSchema;
import dev.tinybase.sql.catalog.SqlType;
import dev.tinybase.sql.catalog.TableSchema;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Checks a parsed statement against a {@link Catalog}: resolves table and column names, infers and
 * checks expression types, validates GROUP BY, and produces a {@link BoundStatement}. Every error
 * is a {@link SqlBindException} pointing at the offending name or operator.
 *
 * <p>Typing rules: arithmetic needs numbers and gives DOUBLE if either side is DOUBLE, else INT;
 * comparisons need two numbers or two values of the same type; AND, OR and NOT need booleans;
 * WHERE, HAVING and ON must be boolean. NULL and {@code ?} have type UNKNOWN and fit anywhere. An
 * INT value can be stored in a DOUBLE column, but not the other way round.
 */
public final class Binder {

  private final Catalog catalog;

  public Binder(Catalog catalog) {
    this.catalog = catalog;
  }

  public BoundStatement bind(Statement statement) {
    return switch (statement) {
      case Statement.Select s -> select(s);
      case Statement.Insert i -> insert(i);
      case Statement.Update u -> update(u);
      case Statement.Delete d -> delete(d);
      case Statement.CreateTable c -> createTable(c);
      case Statement.CreateIndex c -> createIndex(c);
      case Statement.DropTable d -> dropTable(d);
      case Statement.DropIndex d -> dropIndex(d);
      case Statement.Transaction t -> new BoundStatement.Transaction(t.action());
      case Statement.Explain e -> new BoundStatement.Explain(bind(e.statement()));
      case Statement.Analyze a ->
          new BoundStatement.Analyze(a.table() == null ? null : table(a.table()));
    };
  }

  // ---- SELECT ----

  private BoundStatement select(Statement.Select s) {
    List<Source> sources = new ArrayList<>();
    List<Join> joins = new ArrayList<>();
    if (s.from() != null) {
      sources.add(source(s.from(), sources));
    }
    for (Statement.Join join : s.joins()) {
      sources.add(source(join.table(), sources));
      BoundExpr on = new ExprBinder(scope(sources), "ON", null).bind(join.on());
      requireBool(on, join.on().position(), "ON");
      joins.add(new Join(join.kind(), sources.size() - 1, on));
    }
    Scope scope = scope(sources);

    BoundExpr where = null;
    if (s.where() != null) {
      where = new ExprBinder(scope, "WHERE", null).bind(s.where());
      requireBool(where, s.where().position(), "WHERE");
    }
    List<BoundExpr> groupBy = new ArrayList<>();
    for (Expr key : s.groupBy()) {
      groupBy.add(new ExprBinder(scope, "GROUP BY", null).bind(key));
    }

    Clauses clauses = clauses(s, scope, null);
    boolean aggregated = !groupBy.isEmpty() || s.having() != null || clauses.sawAggregate();
    if (aggregated) {
      clauses = clauses(s, scope, groupBy);
    }

    ExprBinder constants = new ExprBinder(null, "LIMIT", null);
    BoundExpr limit = s.limit() == null ? null : integerConstant(constants, s.limit(), "LIMIT");
    BoundExpr offset = s.offset() == null ? null : integerConstant(constants, s.offset(), "OFFSET");
    return new BoundStatement.Select(
        s.distinct(),
        sources,
        joins,
        clauses.outputs(),
        where,
        groupBy,
        clauses.having(),
        clauses.orderBy(),
        limit,
        offset,
        aggregated);
  }

  private record Clauses(
      List<Output> outputs, BoundExpr having, List<Order> orderBy, boolean sawAggregate) {}

  /**
   * Binds the select list, HAVING and ORDER BY. With {@code groupKeys} set, every column outside an
   * aggregate must be one of the keys, or part of an expression that equals a key.
   */
  private Clauses clauses(Statement.Select s, Scope scope, List<BoundExpr> groupKeys) {
    ExprBinder binder = new ExprBinder(scope, null, groupKeys);
    List<Output> outputs = new ArrayList<>();
    List<String> aliases = new ArrayList<>();
    for (Statement.SelectItem item : s.items()) {
      switch (item) {
        case Statement.Star star -> expandStar(star, scope, groupKeys, outputs, aliases);
        case Statement.Projection projection -> {
          BoundExpr expr = binder.bind(projection.expr());
          String name =
              projection.alias() != null
                  ? projection.alias().name()
                  : projection.expr() instanceof Expr.ColumnRef ref
                      ? ref.column().name()
                      : SqlFormatter.format(projection.expr());
          outputs.add(new Output(expr, name));
          aliases.add(projection.alias() == null ? null : projection.alias().name());
        }
      }
    }

    BoundExpr having = null;
    if (s.having() != null) {
      having = binder.bind(s.having());
      requireBool(having, s.having().position(), "HAVING");
    }

    List<Order> orderBy = new ArrayList<>();
    for (Statement.OrderItem item : s.orderBy()) {
      BoundExpr key = orderKey(item.expr(), outputs, aliases, binder);
      if (s.distinct() && outputs.stream().noneMatch(o -> o.expr().equals(key))) {
        throw error(
            item.expr().position(),
            "for SELECT DISTINCT, ORDER BY expressions must appear in the select list");
      }
      orderBy.add(new Order(key, item.descending()));
    }
    return new Clauses(outputs, having, orderBy, binder.sawAggregate);
  }

  private void expandStar(
      Statement.Star star,
      Scope scope,
      List<BoundExpr> groupKeys,
      List<Output> outputs,
      List<String> aliases) {
    if (scope.sources().isEmpty()) {
      throw error(star.position(), "SELECT * needs a FROM clause");
    }
    int only = star.table() == null ? -1 : scope.sourceIndex(star.table());
    for (int s = 0; s < scope.sources().size(); s++) {
      if (only >= 0 && s != only) {
        continue;
      }
      List<Column> columns = scope.sources().get(s).table().columns();
      for (int c = 0; c < columns.size(); c++) {
        Column column = columns.get(c);
        BoundExpr.Column bound = new BoundExpr.Column(s, c, column.name(), column.type());
        if (groupKeys != null && !groupKeys.contains(bound)) {
          throw error(star.position(), notGrouped(column.name()));
        }
        outputs.add(new Output(bound, column.name()));
        aliases.add(null);
      }
    }
  }

  /** ORDER BY accepts a select-list position, a select-list alias, or any expression. */
  private BoundExpr orderKey(
      Expr expr, List<Output> outputs, List<String> aliases, ExprBinder binder) {
    if (expr instanceof Expr.IntLiteral position) {
      if (position.value() < 1 || position.value() > outputs.size()) {
        throw error(
            expr.position(),
            "ORDER BY position "
                + position.value()
                + " is not in the select list (1 to "
                + outputs.size()
                + ")");
      }
      return outputs.get((int) position.value() - 1).expr();
    }
    if (expr instanceof Expr.ColumnRef ref && ref.table() == null) {
      int at = aliases.indexOf(ref.column().name());
      if (at >= 0) {
        return outputs.get(at).expr();
      }
    }
    return binder.bind(expr);
  }

  private BoundExpr integerConstant(ExprBinder binder, Expr expr, String clause) {
    BoundExpr bound = binder.bind(expr);
    if (bound.type() != SqlType.INT && bound.type() != SqlType.UNKNOWN) {
      throw error(expr.position(), clause + " must be an integer but is " + bound.type());
    }
    return bound;
  }

  private Source source(TableRef ref, List<Source> existing) {
    TableSchema schema = table(ref.name());
    Ident aliasIdent = ref.alias() != null ? ref.alias() : ref.name();
    String alias = aliasIdent.name();
    if (existing.stream().anyMatch(s -> s.alias().equals(alias))) {
      throw error(
          aliasIdent.position(),
          "table name '" + alias + "' appears twice in FROM; give one of them an alias");
    }
    return new Source(schema, alias);
  }

  // ---- INSERT, UPDATE, DELETE ----

  private BoundStatement insert(Statement.Insert insert) {
    TableSchema table = table(insert.table());
    List<Integer> columns = new ArrayList<>();
    if (insert.columns().isEmpty()) {
      for (int i = 0; i < table.columns().size(); i++) {
        columns.add(i);
      }
    } else {
      for (Ident name : insert.columns()) {
        int ordinal = column(table, name);
        if (columns.contains(ordinal)) {
          throw error(name.position(), "column '" + name + "' is listed twice");
        }
        columns.add(ordinal);
      }
    }
    for (int i = 0; i < table.columns().size(); i++) {
      Column column = table.columns().get(i);
      if (column.notNull() && !columns.contains(i)) {
        throw error(
            insert.table().position(),
            "column '" + column.name() + "' is NOT NULL and has no default, so INSERT must set it");
      }
    }

    ExprBinder binder = new ExprBinder(null, "VALUES", null);
    List<List<BoundExpr>> rows = new ArrayList<>();
    for (List<Expr> row : insert.rows()) {
      if (row.size() != columns.size()) {
        throw error(
            row.get(0).position(),
            "row has " + row.size() + " values but " + columns.size() + " columns are listed");
      }
      List<BoundExpr> values = new ArrayList<>();
      for (int i = 0; i < row.size(); i++) {
        BoundExpr value = binder.bind(row.get(i));
        checkAssignable(value, table.columns().get(columns.get(i)), row.get(i).position());
        values.add(value);
      }
      rows.add(values);
    }
    return new BoundStatement.Insert(table, columns, rows);
  }

  private BoundStatement update(Statement.Update update) {
    TableSchema table = table(update.table());
    Scope scope = scope(List.of(new Source(table, table.name())));
    ExprBinder binder = new ExprBinder(scope, "SET", null);
    List<BoundStatement.Assignment> assignments = new ArrayList<>();
    Set<Integer> assigned = new HashSet<>();
    for (Statement.Assignment assignment : update.assignments()) {
      int ordinal = column(table, assignment.column());
      if (!assigned.add(ordinal)) {
        throw error(
            assignment.column().position(), "column '" + assignment.column() + "' is set twice");
      }
      BoundExpr value = binder.bind(assignment.value());
      checkAssignable(value, table.columns().get(ordinal), assignment.value().position());
      assignments.add(new BoundStatement.Assignment(ordinal, value));
    }
    return new BoundStatement.Update(table, assignments, where(update.where(), scope));
  }

  private BoundStatement delete(Statement.Delete delete) {
    TableSchema table = table(delete.table());
    Scope scope = scope(List.of(new Source(table, table.name())));
    return new BoundStatement.Delete(table, where(delete.where(), scope));
  }

  private BoundExpr where(Expr where, Scope scope) {
    if (where == null) {
      return null;
    }
    BoundExpr bound = new ExprBinder(scope, "WHERE", null).bind(where);
    requireBool(bound, where.position(), "WHERE");
    return bound;
  }

  private void checkAssignable(BoundExpr value, Column column, Position position) {
    if (value instanceof BoundExpr.Literal literal && literal.value() == null && column.notNull()) {
      throw error(position, "column '" + column.name() + "' is NOT NULL but the value is NULL");
    }
    if (!value.type().assignableTo(column.type())) {
      throw error(
          position,
          "cannot store "
              + value.type()
              + " in column '"
              + column.name()
              + "' of type "
              + column.type());
    }
  }

  // ---- DDL ----

  private BoundStatement createTable(Statement.CreateTable create) {
    String name = create.name().name();
    if (catalog.table(name).isPresent()) {
      if (!create.ifNotExists()) {
        throw error(create.name().position(), "table '" + name + "' already exists");
      }
    } else if (catalog.index(name).isPresent()) {
      throw error(create.name().position(), "'" + name + "' is already used by an index");
    }

    List<String> names = new ArrayList<>();
    List<SqlType> types = new ArrayList<>();
    List<Boolean> notNull = new ArrayList<>();
    List<Integer> primaryKey = new ArrayList<>();
    List<List<Integer>> uniques = new ArrayList<>();
    for (ColumnDef def : create.columns()) {
      if (names.contains(def.name().name())) {
        throw error(def.name().position(), "column '" + def.name() + "' is defined twice");
      }
      SqlType type =
          SqlType.fromName(def.type().name())
              .orElseThrow(
                  () ->
                      error(
                          def.type().position(),
                          "unknown column type '"
                              + def.type()
                              + "' (use INT, DOUBLE, TEXT or BOOL)"));
      if (def.primaryKey()) {
        if (!primaryKey.isEmpty()) {
          throw error(
              def.name().position(),
              "table '"
                  + name
                  + "' has more than one PRIMARY KEY; write PRIMARY KEY (a, b) for a composite key");
        }
        primaryKey.add(names.size());
      }
      if (def.unique()) {
        uniques.add(List.of(names.size()));
      }
      names.add(def.name().name());
      types.add(type);
      notNull.add(def.notNull());
    }
    for (TableConstraint constraint : create.constraints()) {
      List<Integer> ordinals = new ArrayList<>();
      for (Ident column : constraint.columns()) {
        int ordinal = names.indexOf(column.name());
        if (ordinal < 0) {
          throw error(column.position(), "unknown column '" + column + "' in table '" + name + "'");
        }
        if (ordinals.contains(ordinal)) {
          throw error(column.position(), "column '" + column + "' is listed twice");
        }
        ordinals.add(ordinal);
      }
      if (constraint.kind() == ConstraintKind.PRIMARY_KEY) {
        if (!primaryKey.isEmpty()) {
          throw error(constraint.position(), "table '" + name + "' has more than one PRIMARY KEY");
        }
        primaryKey.addAll(ordinals);
      } else {
        uniques.add(ordinals);
      }
    }

    List<Column> columns = new ArrayList<>();
    for (int i = 0; i < names.size(); i++) {
      columns.add(new Column(names.get(i), types.get(i), notNull.get(i) || primaryKey.contains(i)));
    }
    return new BoundStatement.CreateTable(
        new TableSchema(name, columns, primaryKey, uniques), create.ifNotExists());
  }

  private BoundStatement createIndex(Statement.CreateIndex create) {
    String name = create.name().name();
    if (catalog.index(name).isPresent()) {
      if (!create.ifNotExists()) {
        throw error(create.name().position(), "index '" + name + "' already exists");
      }
    } else if (catalog.table(name).isPresent()) {
      throw error(create.name().position(), "'" + name + "' is already used by a table");
    }
    TableSchema table = table(create.table());
    List<Integer> columns = new ArrayList<>();
    for (Ident column : create.columns()) {
      int ordinal = column(table, column);
      if (columns.contains(ordinal)) {
        throw error(column.position(), "column '" + column + "' is listed twice");
      }
      columns.add(ordinal);
    }
    return new BoundStatement.CreateIndex(
        new IndexSchema(name, table.name(), columns, create.unique()), create.ifNotExists());
  }

  private BoundStatement dropTable(Statement.DropTable drop) {
    TableSchema schema = catalog.table(drop.name().name()).orElse(null);
    if (schema == null && !drop.ifExists()) {
      throw unknownTable(drop.name());
    }
    return new BoundStatement.DropTable(drop.name().name(), drop.ifExists(), schema);
  }

  private BoundStatement dropIndex(Statement.DropIndex drop) {
    IndexSchema index = catalog.index(drop.name().name()).orElse(null);
    if (index == null && !drop.ifExists()) {
      throw error(drop.name().position(), "unknown index '" + drop.name() + "'");
    }
    return new BoundStatement.DropIndex(drop.name().name(), drop.ifExists(), index);
  }

  // ---- names ----

  private TableSchema table(Ident name) {
    return catalog.table(name.name()).orElseThrow(() -> unknownTable(name));
  }

  private SqlBindException unknownTable(Ident name) {
    return error(name.position(), "unknown table '" + name + "'");
  }

  private int column(TableSchema table, Ident name) {
    int ordinal = table.columnIndex(name.name());
    if (ordinal < 0) {
      throw error(name.position(), "table '" + table.name() + "' has no column '" + name + "'");
    }
    return ordinal;
  }

  private static Scope scope(List<Source> sources) {
    return new Scope(List.copyOf(sources));
  }

  /** The tables a query can refer to, in FROM order. */
  private record Scope(List<Source> sources) {

    int sourceIndex(Ident table) {
      for (int i = 0; i < sources.size(); i++) {
        if (sources.get(i).alias().equals(table.name())) {
          return i;
        }
      }
      String known =
          sources.isEmpty()
              ? "this query has no tables"
              : "tables in this query: "
                  + sources.stream().map(Source::alias).collect(Collectors.joining(", "));
      throw error(table.position(), "unknown table '" + table + "' (" + known + ")");
    }

    BoundExpr.Column resolve(Expr.ColumnRef ref) {
      Ident column = ref.column();
      if (ref.table() != null) {
        int source = sourceIndex(ref.table());
        TableSchema table = sources.get(source).table();
        int ordinal = table.columnIndex(column.name());
        if (ordinal < 0) {
          throw error(
              column.position(), "table '" + ref.table() + "' has no column '" + column + "'");
        }
        return bound(source, ordinal, table);
      }
      BoundExpr.Column found = null;
      for (int s = 0; s < sources.size(); s++) {
        TableSchema table = sources.get(s).table();
        int ordinal = table.columnIndex(column.name());
        if (ordinal >= 0) {
          if (found != null) {
            throw error(
                column.position(),
                "column '"
                    + column
                    + "' is ambiguous: it is in both '"
                    + sources.get(found.source()).alias()
                    + "' and '"
                    + sources.get(s).alias()
                    + "'; write it as table.column");
          }
          found = bound(s, ordinal, table);
        }
      }
      if (found == null) {
        throw error(column.position(), "unknown column '" + column + "'");
      }
      return found;
    }

    private static BoundExpr.Column bound(int source, int ordinal, TableSchema table) {
      Column column = table.columns().get(ordinal);
      return new BoundExpr.Column(source, ordinal, column.name(), column.type());
    }
  }

  // ---- expressions ----

  /**
   * Binds expressions in one clause. {@code noAggregatesIn} names the clause when aggregate
   * functions are forbidden there. {@code groupKeys}, when set, requires every column to be
   * grouped.
   */
  private static final class ExprBinder {
    private final Scope scope;
    private final String noAggregatesIn;
    private final List<BoundExpr> groupKeys;
    private boolean inAggregate;
    boolean sawAggregate;

    ExprBinder(Scope scope, String noAggregatesIn, List<BoundExpr> groupKeys) {
      this.scope = scope;
      this.noAggregatesIn = noAggregatesIn;
      this.groupKeys = groupKeys;
    }

    BoundExpr bind(Expr expr) {
      if (groupKeys != null && !inAggregate) {
        BoundExpr whole = probe(expr);
        if (whole != null && groupKeys.contains(whole)) {
          return whole;
        }
      }
      return switch (expr) {
        case Expr.IntLiteral e -> new BoundExpr.Literal(e.value(), SqlType.INT);
        case Expr.DoubleLiteral e -> new BoundExpr.Literal(e.value(), SqlType.DOUBLE);
        case Expr.StringLiteral e -> new BoundExpr.Literal(e.value(), SqlType.TEXT);
        case Expr.BoolLiteral e -> new BoundExpr.Literal(e.value(), SqlType.BOOL);
        case Expr.NullLiteral e -> new BoundExpr.Literal(null, SqlType.UNKNOWN);
        case Expr.Parameter e -> new BoundExpr.Param(e.index());
        case Expr.ColumnRef e -> column(e);
        case Expr.Unary e -> unary(e);
        case Expr.Binary e -> binary(e);
        case Expr.Like e -> like(e);
        case Expr.InList e -> inList(e);
        case Expr.Between e -> between(e);
        case Expr.IsNull e -> new BoundExpr.IsNull(bind(e.value()), e.negated());
        case Expr.Call e -> call(e);
      };
    }

    /** Binds without grouping rules, to see whether the whole expression is a GROUP BY key. */
    private BoundExpr probe(Expr expr) {
      try {
        return new ExprBinder(scope, "GROUP BY", null).bind(expr);
      } catch (SqlBindException e) {
        return null;
      }
    }

    private BoundExpr column(Expr.ColumnRef ref) {
      if (scope == null) {
        throw error(ref.position(), "column '" + ref.column() + "' cannot be used here");
      }
      BoundExpr.Column column = scope.resolve(ref);
      if (groupKeys != null && !inAggregate) {
        throw error(ref.position(), notGrouped(column.name()));
      }
      return column;
    }

    private BoundExpr unary(Expr.Unary e) {
      BoundExpr operand = bind(e.operand());
      if (e.op() == UnaryOp.NEG) {
        if (!isNumericOrUnknown(operand.type())) {
          throw error(e.position(), "unary - needs a number but got " + operand.type());
        }
        return new BoundExpr.Unary(UnaryOp.NEG, operand, operand.type());
      }
      if (!isBoolOrUnknown(operand.type())) {
        throw error(e.position(), "NOT needs a boolean but got " + operand.type());
      }
      return new BoundExpr.Unary(UnaryOp.NOT, operand, SqlType.BOOL);
    }

    private BoundExpr binary(Expr.Binary e) {
      BoundExpr left = bind(e.left());
      BoundExpr right = bind(e.right());
      SqlType lt = left.type();
      SqlType rt = right.type();
      BinaryOp op = e.op();
      SqlType type;
      if (op.isArithmetic()) {
        if (!isNumericOrUnknown(lt) || !isNumericOrUnknown(rt)) {
          throw error(
              e.position(),
              "operator " + op.symbol() + " needs numbers but got " + lt + " and " + rt);
        }
        type = lt == SqlType.DOUBLE || rt == SqlType.DOUBLE ? SqlType.DOUBLE : SqlType.INT;
      } else if (op.isComparison()) {
        if (!comparable(lt, rt)) {
          throw error(e.position(), "cannot compare " + lt + " with " + rt);
        }
        type = SqlType.BOOL;
      } else {
        if (!isBoolOrUnknown(lt) || !isBoolOrUnknown(rt)) {
          throw error(
              e.position(),
              "operator " + op.symbol() + " needs booleans but got " + lt + " and " + rt);
        }
        type = SqlType.BOOL;
      }
      return new BoundExpr.Binary(op, left, right, type);
    }

    private BoundExpr like(Expr.Like e) {
      BoundExpr value = bind(e.value());
      BoundExpr pattern = bind(e.pattern());
      if (!isTextOrUnknown(value.type()) || !isTextOrUnknown(pattern.type())) {
        throw error(
            e.position(), "LIKE needs text but got " + value.type() + " and " + pattern.type());
      }
      return new BoundExpr.Like(value, pattern, e.negated());
    }

    private BoundExpr inList(Expr.InList e) {
      BoundExpr value = bind(e.value());
      List<BoundExpr> items = new ArrayList<>();
      for (Expr item : e.items()) {
        BoundExpr bound = bind(item);
        if (!comparable(value.type(), bound.type())) {
          throw error(
              item.position(),
              "cannot compare " + value.type() + " with " + bound.type() + " in IN list");
        }
        items.add(bound);
      }
      return new BoundExpr.InList(value, items, e.negated());
    }

    private BoundExpr between(Expr.Between e) {
      BoundExpr value = bind(e.value());
      BoundExpr low = bind(e.low());
      BoundExpr high = bind(e.high());
      for (BoundExpr bound : List.of(low, high)) {
        if (!comparable(value.type(), bound.type())) {
          throw error(
              e.position(),
              "cannot compare " + value.type() + " with " + bound.type() + " in BETWEEN");
        }
      }
      return new BoundExpr.Between(value, low, high, e.negated());
    }

    private BoundExpr call(Expr.Call e) {
      String name = e.name().name();
      AggFunc function =
          AggFunc.fromName(name)
              .orElseThrow(
                  () ->
                      error(
                          e.position(),
                          "unknown function '"
                              + name
                              + "' (supported: COUNT, SUM, AVG, MIN, MAX)"));
      if (noAggregatesIn != null) {
        throw error(
            e.position(), "aggregate function " + name + " is not allowed in " + noAggregatesIn);
      }
      if (inAggregate) {
        throw error(e.position(), "aggregate functions cannot be nested");
      }
      sawAggregate = true;
      if (e.star()) {
        if (function != AggFunc.COUNT) {
          throw error(e.position(), name + "(*) is not supported; only COUNT(*) is");
        }
        return new BoundExpr.Aggregate(AggFunc.COUNT, null, false, SqlType.INT);
      }
      if (e.args().size() != 1) {
        throw error(e.position(), name + " takes exactly one argument but got " + e.args().size());
      }
      Expr argument = e.args().get(0);
      inAggregate = true;
      BoundExpr arg;
      try {
        arg = bind(argument);
      } finally {
        inAggregate = false;
      }
      SqlType type =
          switch (function) {
            case COUNT -> SqlType.INT;
            case SUM, AVG -> {
              if (!isNumericOrUnknown(arg.type())) {
                throw error(argument.position(), name + " needs a number but got " + arg.type());
              }
              yield function == AggFunc.AVG || arg.type() == SqlType.DOUBLE
                  ? SqlType.DOUBLE
                  : SqlType.INT;
            }
            case MIN, MAX -> arg.type();
          };
      return new BoundExpr.Aggregate(function, arg, e.distinct(), type);
    }
  }

  // ---- type rules ----

  private static boolean isNumericOrUnknown(SqlType type) {
    return type.isNumeric() || type == SqlType.UNKNOWN;
  }

  private static boolean isBoolOrUnknown(SqlType type) {
    return type == SqlType.BOOL || type == SqlType.UNKNOWN;
  }

  private static boolean isTextOrUnknown(SqlType type) {
    return type == SqlType.TEXT || type == SqlType.UNKNOWN;
  }

  private static boolean comparable(SqlType a, SqlType b) {
    return a == SqlType.UNKNOWN
        || b == SqlType.UNKNOWN
        || (a.isNumeric() && b.isNumeric())
        || a == b;
  }

  private static void requireBool(BoundExpr expr, Position position, String clause) {
    if (!isBoolOrUnknown(expr.type())) {
      throw error(position, clause + " must be a boolean expression but is " + expr.type());
    }
  }

  private static String notGrouped(String column) {
    return "column '"
        + column
        + "' must appear in the GROUP BY clause or be used in an aggregate function";
  }

  private static SqlBindException error(Position position, String message) {
    return new SqlBindException(message, position);
  }
}
