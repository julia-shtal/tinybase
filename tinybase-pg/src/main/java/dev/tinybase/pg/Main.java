package dev.tinybase.pg;

import dev.tinybase.api.Database;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Command line entry point: {@code tinybase-server <file> [--host <address>] [--port <port>]}.
 * Listens on 127.0.0.1:5432 by default and runs until the process is stopped.
 */
public final class Main {

  private static final String USAGE =
      "usage: tinybase-server <database file> [--host <address>] [--port <port>]";

  /** The parsed command line. */
  record Options(Path file, String host, int port) {}

  private Main() {}

  public static void main(String[] args) throws IOException, InterruptedException {
    Options options = parse(args);
    if (options == null) {
      System.err.println(USAGE);
      System.exit(2);
      return;
    }
    try (Database database = Database.open(options.file());
        PgServer server =
            PgServer.start(database, InetAddress.getByName(options.host()), options.port())) {
      announce(System.out, options.host(), server.port());
      CountDownLatch forever = new CountDownLatch(1);
      Runtime.getRuntime().addShutdownHook(new Thread(forever::countDown));
      forever.await();
    }
  }

  static void announce(PrintStream out, String host, int port) {
    out.println("TinyBase is listening on " + host + ":" + port + " (no authentication)");
    out.println("connect with: psql -h " + host + " -p " + port + " -U any any");
  }

  /** Returns null if the arguments are not valid. */
  static Options parse(String[] args) {
    if (args.length == 0 || args[0].startsWith("-")) {
      return null;
    }
    String host = "127.0.0.1";
    int port = 5432;
    for (int i = 1; i < args.length; i += 2) {
      if (i + 1 >= args.length) {
        return null;
      }
      switch (args[i]) {
        case "--host" -> host = args[i + 1];
        case "--port" -> {
          try {
            port = Integer.parseInt(args[i + 1]);
          } catch (NumberFormatException e) {
            return null;
          }
          if (port < 0 || port > 65535) {
            return null;
          }
        }
        default -> {
          return null;
        }
      }
    }
    return new Options(Path.of(args[0]), host, port);
  }
}
