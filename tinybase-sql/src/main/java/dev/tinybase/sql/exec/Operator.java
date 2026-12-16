package dev.tinybase.sql.exec;

/**
 * A Volcano iterator. {@link #open()} prepares it (and may be called again after {@link #close()}
 * to restart), {@link #next()} returns the next row or null at the end, and {@link #close()}
 * releases resources.
 */
interface Operator {

  void open();

  Object[] next();

  void close();
}
