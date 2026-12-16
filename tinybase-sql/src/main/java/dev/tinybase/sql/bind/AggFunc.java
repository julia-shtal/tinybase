package dev.tinybase.sql.bind;

import java.util.Locale;
import java.util.Optional;

public enum AggFunc {
  COUNT,
  SUM,
  AVG,
  MIN,
  MAX;

  static Optional<AggFunc> fromName(String name) {
    try {
      return Optional.of(valueOf(name.toUpperCase(Locale.ROOT)));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }
}
