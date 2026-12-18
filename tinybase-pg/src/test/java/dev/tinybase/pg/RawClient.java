package dev.tinybase.pg;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A minimal protocol client for tests: it sends messages byte by byte and returns what came back.
 */
final class RawClient implements AutoCloseable {

  /** One message from the server. */
  record Message(char type, byte[] body) {
    Reader reader() {
      return new Reader(body);
    }

    /** The value of an ErrorResponse field such as {@code C} (SQLSTATE) or {@code M}. */
    String field(char code) {
      Reader reader = reader();
      while (true) {
        int c = reader.byteValue();
        if (c == 0) {
          return null;
        }
        String value = reader.cstr();
        if (c == code) {
          return value;
        }
      }
    }

    String text() {
      return reader().cstr();
    }
  }

  private final Socket socket;
  private final DataInputStream in;
  private final OutputStream out;

  RawClient(int port) throws IOException {
    socket = new Socket(InetAddress.getLoopbackAddress(), port);
    socket.setSoTimeout(10_000);
    in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
    out = socket.getOutputStream();
  }

  /**
   * Connects and completes the startup; the messages up to the first ReadyForQuery are returned.
   */
  static RawClient connect(int port) throws IOException {
    RawClient client = new RawClient(port);
    client.startup(3, 0, "user", "test", "database", "db");
    client.readUntilReady();
    return client;
  }

  void startup(int major, int minor, String... parameters) throws IOException {
    Buf body = new Buf().int32(major << 16 | minor);
    for (String parameter : parameters) {
      body.cstr(parameter);
    }
    body.byteValue(0);
    raw(new Buf().int32(body.size() + 4).bytes(trim(body)));
  }

  void raw(Buf bytes) throws IOException {
    out.write(bytes.array(), 0, bytes.size());
    out.flush();
  }

  void rawBytes(byte[] bytes) throws IOException {
    out.write(bytes);
    out.flush();
  }

  private static byte[] trim(Buf buf) {
    byte[] bytes = new byte[buf.size()];
    System.arraycopy(buf.array(), 0, bytes, 0, bytes.length);
    return bytes;
  }

  void send(char type, Buf body) throws IOException {
    Buf message = new Buf().byteValue(type).int32(body.size() + 4).bytes(trim(body));
    raw(message);
  }

  void query(String sql) throws IOException {
    send('Q', new Buf().cstr(sql));
  }

  void parse(String name, String sql, int... types) throws IOException {
    Buf body = new Buf().cstr(name).cstr(sql).int16(types.length);
    for (int type : types) {
      body.int32(type);
    }
    send('P', body);
  }

  /** Binds text parameters (null for NULL) with the given result formats. */
  void bindText(String portal, String statement, String[] values, int... resultFormats)
      throws IOException {
    Buf body = new Buf().cstr(portal).cstr(statement).int16(0).int16(values.length);
    for (String value : values) {
      if (value == null) {
        body.int32(-1);
      } else {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        body.int32(bytes.length).bytes(bytes);
      }
    }
    body.int16(resultFormats.length);
    for (int format : resultFormats) {
      body.int16(format);
    }
    send('B', body);
  }

  void describe(char kind, String name) throws IOException {
    send('D', new Buf().byteValue(kind).cstr(name));
  }

  void execute(String portal, int maxRows) throws IOException {
    send('E', new Buf().cstr(portal).int32(maxRows));
  }

  void close(char kind, String name) throws IOException {
    send('C', new Buf().byteValue(kind).cstr(name));
  }

  void sync() throws IOException {
    send('S', new Buf());
  }

  /** One byte that is not part of a message, such as the answer to an SSL request. */
  int readRawByte() throws IOException {
    return in.read();
  }

  /** The next message, or null when the server closed the connection. */
  Message read() throws IOException {
    int type;
    try {
      type = in.read();
    } catch (java.net.SocketException e) {
      return null;
    }
    if (type < 0) {
      return null;
    }
    int length = in.readInt();
    byte[] body = new byte[length - 4];
    try {
      in.readFully(body);
    } catch (EOFException e) {
      return null;
    }
    return new Message((char) type, body);
  }

  /** Reads up to and including the next ReadyForQuery (or the end of the connection). */
  List<Message> readUntilReady() throws IOException {
    List<Message> messages = new ArrayList<>();
    Message message;
    while ((message = read()) != null) {
      messages.add(message);
      if (message.type() == 'Z') {
        break;
      }
    }
    return messages;
  }

  /** Runs a simple query and returns everything up to its ReadyForQuery. */
  List<Message> simple(String sql) throws IOException {
    query(sql);
    return readUntilReady();
  }

  /** The type letters of the messages, for example {@code "TDDCZ"}. */
  static String types(List<Message> messages) {
    StringBuilder types = new StringBuilder();
    messages.forEach(m -> types.append(m.type()));
    return types.toString();
  }

  /** The text values of a DataRow; null for NULL. */
  static List<String> row(Message dataRow) {
    Reader reader = dataRow.reader();
    int count = reader.int16();
    List<String> values = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      int length = reader.int32();
      values.add(length < 0 ? null : new String(reader.bytes(length), StandardCharsets.UTF_8));
    }
    return values;
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }
}
