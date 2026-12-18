package dev.tinybase.pg;

import dev.tinybase.api.Database;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A server for the PostgreSQL wire protocol (version 3) on top of one {@link Database}: clients
 * such as {@code psql} or the PostgreSQL JDBC driver connect over TCP and run SQL. Every connection
 * gets a thread; all of them share the database, so queries run in parallel and writes one at a
 * time.
 *
 * <p>There is no authentication, no TLS and no way to cancel a running statement: a client is
 * trusted with whatever user name it sends. Bind it to the loopback address (the default of {@link
 * Main}) unless the network is trusted.
 */
public final class PgServer implements AutoCloseable {

  /** Connections beyond this many are refused, so a client cannot exhaust the threads. */
  static final int MAX_CONNECTIONS = 100;

  private final Database database;
  private final ServerSocket listener;
  private final Thread acceptor;
  private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
  private final AtomicInteger nextProcessId = new AtomicInteger(1);
  private final SecureRandom random = new SecureRandom();

  private PgServer(Database database, ServerSocket listener) {
    this.database = database;
    this.listener = listener;
    this.acceptor = new Thread(this::acceptLoop, "tinybase-pg-accept");
    this.acceptor.setDaemon(true);
  }

  /** Starts listening; port 0 picks a free port, which {@link #port()} then reports. */
  public static PgServer start(Database database, InetAddress address, int port)
      throws IOException {
    ServerSocket listener = new ServerSocket();
    try {
      listener.bind(new InetSocketAddress(address, port));
    } catch (IOException | RuntimeException e) {
      listener.close();
      throw e;
    }
    PgServer server = new PgServer(database, listener);
    server.acceptor.start();
    return server;
  }

  public int port() {
    return listener.getLocalPort();
  }

  private void acceptLoop() {
    while (!listener.isClosed()) {
      Socket client;
      try {
        client = listener.accept();
      } catch (IOException e) {
        return;
      }
      if (clients.size() >= MAX_CONNECTIONS) {
        refuse(client);
        continue;
      }
      clients.add(client);
      PgSession session =
          new PgSession(database, client, nextProcessId.getAndIncrement(), random.nextInt());
      Thread thread =
          new Thread(
              () -> {
                try {
                  session.run();
                } finally {
                  clients.remove(client);
                }
              },
              "tinybase-pg-session-" + client.getPort());
      thread.setDaemon(true);
      thread.start();
    }
  }

  /** Tells the client why it is turned away, in the form a client reads before startup. */
  private static void refuse(Socket client) {
    try (client) {
      Buf fields = new Buf();
      fields.byteValue('S').cstr("FATAL");
      fields.byteValue('V').cstr("FATAL");
      fields.byteValue('C').cstr("53300");
      fields.byteValue('M').cstr("too many connections");
      fields.byteValue(0);
      int length = fields.size() + 4;
      var out = client.getOutputStream();
      out.write('E');
      out.write(
          new byte[] {
            (byte) (length >> 24), (byte) (length >> 16), (byte) (length >> 8), (byte) length
          });
      out.write(fields.array(), 0, fields.size());
      out.flush();
    } catch (IOException e) {
      // the client is gone already
    }
  }

  /** Stops listening and disconnects every client; open transactions are rolled back. */
  @Override
  public void close() {
    try {
      listener.close();
    } catch (IOException e) {
      // already closed
    }
    for (Socket client : clients) {
      try {
        client.close();
      } catch (IOException e) {
        // already closed
      }
    }
    try {
      acceptor.join(5_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
