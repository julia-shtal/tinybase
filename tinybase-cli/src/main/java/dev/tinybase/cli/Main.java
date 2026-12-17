package dev.tinybase.cli;

import dev.tinybase.api.Database;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

/**
 * Command line entry point: {@code tinybase <file> [-c <sql>]...}. With {@code -c} it runs the
 * given text and exits; otherwise it reads statements from the terminal (with line editing and a
 * history in {@code ~/.tinybase_history}) or from standard input when that is not a terminal. The
 * exit status is 1 if anything failed.
 */
public final class Main {

  private static final String USAGE = "usage: tinybase <database file> [-c <sql>]...";

  private Main() {}

  public static void main(String[] args) throws IOException {
    System.exit(run(args, System.in, utf8(System.out), utf8(System.err)));
  }

  private static PrintStream utf8(PrintStream stream) {
    return new PrintStream(stream, true, StandardCharsets.UTF_8);
  }

  static int run(String[] args, java.io.InputStream in, PrintStream out, PrintStream err)
      throws IOException {
    if (args.length == 0 || args[0].startsWith("-")) {
      err.println(USAGE);
      return 2;
    }
    List<String> commands = new ArrayList<>();
    for (int i = 1; i < args.length; i += 2) {
      if (!args[i].equals("-c") || i + 1 >= args.length) {
        err.println(USAGE);
        return 2;
      }
      commands.add(args[i + 1]);
    }
    try (Database db = Database.open(Path.of(args[0]))) {
      Shell shell = new Shell(db, out, err);
      if (!commands.isEmpty()) {
        for (String sql : commands) {
          shell.feed(sql);
          shell.finish();
        }
      } else {
        Terminal terminal = in == System.in ? systemTerminal() : null;
        if (terminal == null) {
          piped(shell, in);
        } else {
          interactive(shell, terminal, out);
        }
      }
      return shell.failed() ? 1 : 0;
    } catch (RuntimeException e) {
      err.println("Error: " + e.getMessage());
      return 1;
    }
  }

  private static void piped(Shell shell, java.io.InputStream in) throws IOException {
    BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    String line;
    while ((line = reader.readLine()) != null) {
      if (!shell.feed(line)) {
        return;
      }
    }
    shell.finish();
  }

  /** A real terminal, or null when input is redirected or no terminal can be used. */
  private static Terminal systemTerminal() {
    try {
      Terminal terminal = TerminalBuilder.builder().system(true).dumb(false).build();
      if (terminal.getType().startsWith(Terminal.TYPE_DUMB)) {
        terminal.close();
        return null;
      }
      return terminal;
    } catch (IOException | IllegalStateException e) {
      return null;
    }
  }

  private static void interactive(Shell shell, Terminal terminal, PrintStream out)
      throws IOException {
    try (terminal) {
      LineReader reader =
          LineReaderBuilder.builder()
              .terminal(terminal)
              .variable(
                  LineReader.HISTORY_FILE,
                  Path.of(System.getProperty("user.home"), ".tinybase_history"))
              .build();
      out.println("TinyBase shell. Type .help for help, .quit to leave.");
      while (true) {
        String line;
        try {
          line = reader.readLine(shell.prompt());
        } catch (UserInterruptException e) {
          shell.cancelInput();
          continue;
        } catch (EndOfFileException e) {
          shell.finish();
          return;
        }
        if (!shell.feed(line)) {
          return;
        }
      }
    }
  }
}
