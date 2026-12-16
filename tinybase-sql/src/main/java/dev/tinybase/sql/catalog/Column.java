package dev.tinybase.sql.catalog;

public record Column(String name, SqlType type, boolean notNull) {}
