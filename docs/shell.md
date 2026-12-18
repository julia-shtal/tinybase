# The shell

```bash
java -jar tinybase-cli/target/tinybase.jar shop.tbdb
```

Type `.help` in the shell for its commands: `.tables`, `.schema [name]`, `.timer on|off`, `.quit`. Statements end with `;` and may span lines; the history is kept in `~/.tinybase_history`. `-c "<sql>"` runs a statement and exits, and standard input that is not a terminal is read as a script (the exit status is 1 if a statement failed):

```bash
java -jar tinybase-cli/target/tinybase.jar shop.tbdb -c "SELECT COUNT(*) FROM item"
java -jar tinybase-cli/target/tinybase.jar shop.tbdb < schema.sql
```
