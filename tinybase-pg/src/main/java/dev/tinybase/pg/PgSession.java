package dev.tinybase.pg;

import dev.tinybase.api.Database;
import dev.tinybase.sql.ast.Statement;
import dev.tinybase.sql.exec.Result;
import dev.tinybase.sql.parser.Parser;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One client connection: the startup handshake, then messages until the client says goodbye or the
 * connection breaks. It runs on a thread of its own, which matters because the engine ties a
 * transaction ({@code BEGIN} to {@code COMMIT}) to the thread that began it. Both the simple query
 * protocol ({@code Q}) and the extended one (Parse, Bind, Describe, Execute, Close, Sync, Flush)
 * are served, with parameters and results in text or binary format.
 */
final class PgSession implements Runnable {

  private static final int SSL_REQUEST = 80877103;
  private static final int GSSENC_REQUEST = 80877104;
  private static final int CANCEL_REQUEST = 80877102;
  private static final int MAX_STARTUP = 10_000;
  static final int MAX_MESSAGE = 64 << 20;

  /** A statement as the client prepared it; {@code statement} is null for an empty query. */
  private record Prepared(
      Placeholders placeholders, Statement statement, String fixedTag, int[] parameterTypes) {}

  /** A prepared statement with its values, and the rows not yet sent when it was suspended. */
  private static final class Portal {
    final Prepared prepared;
    final Object[] values;
    final int[] resultFormats;
    Result result;
    int sent;

    Portal(Prepared prepared, Object[] values, int[] resultFormats) {
      this.prepared = prepared;
      this.values = values;
      this.resultFormats = resultFormats;
    }
  }

  private final Database database;
  private final Socket socket;
  private final int processId;
  private final int secret;
  private final Map<String, Prepared> statements = new HashMap<>();
  private final Map<String, Portal> portals = new HashMap<>();
  private DataInputStream in;
  private OutputStream out;
  private boolean skipUntilSync;

  PgSession(Database database, Socket socket, int processId, int secret) {
    this.database = database;
    this.socket = socket;
    this.processId = processId;
    this.secret = secret;
  }

  @Override
  public void run() {
    try (socket) {
      socket.setTcpNoDelay(true);
      in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
      out = new BufferedOutputStream(socket.getOutputStream());
      if (startup()) {
        serve();
      }
    } catch (IOException e) {
      // the client went away; nothing to tell it
    } finally {
      rollbackOpenTransaction();
    }
  }

  private void rollbackOpenTransaction() {
    try {
      if (database.hasOpenTransaction()) {
        database.execute("ROLLBACK");
      }
    } catch (RuntimeException e) {
      // the database is closing or the transaction is already gone
    }
  }

  // ---- startup ----

  /** Answers the startup packets; returns false if the connection should end. */
  private boolean startup() throws IOException {
    try {
      while (true) {
        int length = in.readInt();
        if (length < 8 || length > MAX_STARTUP) {
          throw PgException.violation("invalid startup packet length");
        }
        int code = in.readInt();
        byte[] rest = new byte[length - 8];
        in.readFully(rest);
        if (code == SSL_REQUEST || code == GSSENC_REQUEST) {
          out.write('N');
          out.flush();
        } else if (code == CANCEL_REQUEST) {
          return false;
        } else if ((code >>> 16) != 3) {
          throw new PgException(
              PgException.FEATURE_NOT_SUPPORTED,
              "unsupported frontend protocol " + (code >>> 16) + "." + (code & 0xFFFF),
              true);
        } else {
          welcome(code & 0xFFFF, rest);
          return true;
        }
      }
    } catch (PgException e) {
      sendError("FATAL", e);
      out.flush();
      return false;
    }
  }

  private void welcome(int minor, byte[] parameters) throws IOException {
    Reader reader = new Reader(parameters);
    List<String> unknownOptions = new ArrayList<>();
    while (!reader.atEnd()) {
      String name = reader.cstr();
      if (name.isEmpty()) {
        break;
      }
      reader.cstr();
      if (name.startsWith("_pq_.")) {
        unknownOptions.add(name);
      }
    }
    if (minor > 0 || !unknownOptions.isEmpty()) {
      Buf negotiate = new Buf().int32(0).int32(unknownOptions.size());
      unknownOptions.forEach(negotiate::cstr);
      send('v', negotiate);
    }
    send('R', new Buf().int32(0));
    status("server_version", "14.0");
    status("server_encoding", "UTF8");
    status("client_encoding", "UTF8");
    status("DateStyle", "ISO, MDY");
    status("integer_datetimes", "on");
    status("standard_conforming_strings", "on");
    status("TimeZone", "UTC");
    status("IntervalStyle", "postgres");
    send('K', new Buf().int32(processId).int32(secret));
    readyForQuery();
    out.flush();
  }

  private void status(String name, String value) throws IOException {
    send('S', new Buf().cstr(name).cstr(value));
  }

  // ---- message loop ----

  private void serve() throws IOException {
    while (true) {
      int type = in.read();
      if (type < 0 || type == 'X') {
        return;
      }
      byte[] body;
      try {
        int length = in.readInt();
        if (length < 4 || length - 4 > MAX_MESSAGE) {
          throw PgException.violation("invalid message length " + length);
        }
        body = new byte[length - 4];
        in.readFully(body);
      } catch (PgException e) {
        sendError("FATAL", e);
        out.flush();
        return;
      }
      if (skipUntilSync && type != 'S') {
        continue;
      }
      try {
        handle(type, new Reader(body));
      } catch (PgException e) {
        if (e.fatal()) {
          sendError("FATAL", e);
          out.flush();
          return;
        }
        fail(type, e);
      } catch (RuntimeException e) {
        fail(type, PgException.of(e));
      }
    }
  }

  /** Reports a failed message; the extended protocol then ignores messages up to the Sync. */
  private void fail(int type, PgException error) throws IOException {
    sendError("ERROR", error);
    if (type == 'Q') {
      readyForQuery();
    } else {
      skipUntilSync = true;
    }
    out.flush();
  }

  private void handle(int type, Reader message) throws IOException {
    switch (type) {
      case 'Q' -> simpleQuery(message);
      case 'P' -> parse(message);
      case 'B' -> bind(message);
      case 'D' -> describe(message);
      case 'E' -> execute(message);
      case 'C' -> close(message);
      case 'S' -> {
        message.finish();
        skipUntilSync = false;
        readyForQuery();
        out.flush();
      }
      case 'H' -> {
        message.finish();
        out.flush();
      }
      default -> throw PgException.violation("invalid message type " + (char) type);
    }
  }

  // ---- simple query ----

  private void simpleQuery(Reader message) throws IOException {
    String sql = message.cstr();
    message.finish();
    String setTag = setTag(sql);
    if (setTag != null) {
      complete(setTag);
    } else {
      List<Statement> script = Parser.parseScript(sql);
      if (script.isEmpty()) {
        send('I', new Buf());
      }
      for (Statement statement : script) {
        Result result = database.execute(statement);
        sendResult(statement, result, new int[0], 0, Integer.MAX_VALUE, true);
      }
    }
    readyForQuery();
    out.flush();
  }

  /**
   * Clients configure the session with SET (encoding, application name, ...), which TinyBase does
   * not have; it is acknowledged and ignored. Returns the command tag, or null for any other text.
   */
  private static String setTag(String sql) {
    String text = sql.strip();
    if (text.endsWith(";")) {
      text = text.substring(0, text.length() - 1);
    }
    String word = text.split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
    boolean single = text.indexOf(';') < 0;
    return single && (word.equals("SET") || word.equals("RESET")) ? word : null;
  }

  // ---- extended protocol ----

  private void parse(Reader message) throws IOException {
    String name = message.cstr();
    String sql = message.cstr();
    int declared = message.int16();
    int[] types = new int[Math.max(declared, 0)];
    for (int i = 0; i < types.length; i++) {
      types[i] = message.int32();
    }
    message.finish();
    if (!name.isEmpty() && statements.containsKey(name)) {
      throw new PgException("42P05", "prepared statement \"" + name + "\" already exists");
    }
    Placeholders placeholders = Placeholders.rewrite(sql);
    String fixedTag = setTag(sql);
    Statement statement = null;
    if (fixedTag == null && !sql.isBlank()) {
      statement = Parser.parse(placeholders.sql());
    }
    int count = Math.max(placeholders.count(), types.length);
    int[] parameterTypes = new int[count];
    System.arraycopy(types, 0, parameterTypes, 0, types.length);
    statements.put(name, new Prepared(placeholders, statement, fixedTag, parameterTypes));
    send('1', new Buf());
  }

  private void bind(Reader message) throws IOException {
    String portalName = message.cstr();
    String statementName = message.cstr();
    Prepared prepared = statements.get(statementName);
    if (prepared == null) {
      throw new PgException("26000", "prepared statement \"" + statementName + "\" does not exist");
    }
    int[] parameterFormats = shorts(message);
    int count = message.int16();
    int[] types = prepared.parameterTypes();
    checkFormatCount(parameterFormats, types.length);
    if (count != types.length) {
      throw new PgException(
          PgException.PROTOCOL_VIOLATION,
          "bind message supplies "
              + count
              + " parameters, but prepared statement requires "
              + types.length);
    }
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      int length = message.int32();
      if (length >= 0) {
        int format = format(parameterFormats, i);
        values[i] = PgTypes.decode(message.bytes(length), types[i], format);
      } else if (length != -1) {
        throw PgException.violation("invalid parameter length " + length);
      }
    }
    int[] resultFormats = shorts(message);
    message.finish();
    if (!portalName.isEmpty() && portals.containsKey(portalName)) {
      throw new PgException("42P03", "portal \"" + portalName + "\" already exists");
    }
    portals.put(portalName, new Portal(prepared, values, resultFormats));
    send('2', new Buf());
  }

  private static int[] shorts(Reader message) {
    int count = message.int16();
    if (count < 0) {
      throw PgException.violation("invalid format code count");
    }
    int[] values = new int[count];
    for (int i = 0; i < count; i++) {
      values[i] = message.int16();
      if (values[i] != PgTypes.TEXT_FORMAT && values[i] != PgTypes.BINARY_FORMAT) {
        throw new PgException(
            PgException.PROTOCOL_VIOLATION, "unsupported format code: " + values[i]);
      }
    }
    return values;
  }

  /** The format of item {@code index}: none given means text, one means all, else one each. */
  private static int format(int[] formats, int index) {
    if (formats.length == 0) {
      return PgTypes.TEXT_FORMAT;
    }
    return formats.length == 1 ? formats[0] : formats[index];
  }

  /** A client gives no format code, one for all values, or one for each of {@code count}. */
  private static void checkFormatCount(int[] formats, int count) {
    if (formats.length > 1 && formats.length != count) {
      throw new PgException(
          PgException.PROTOCOL_VIOLATION,
          "got " + formats.length + " format codes for " + count + " values");
    }
  }

  private void describe(Reader message) throws IOException {
    int kind = message.byteValue();
    String name = message.cstr();
    message.finish();
    if (kind == 'S') {
      Prepared prepared = statements.get(name);
      if (prepared == null) {
        throw new PgException("26000", "prepared statement \"" + name + "\" does not exist");
      }
      Buf types = new Buf().int16(prepared.parameterTypes().length);
      for (int oid : prepared.parameterTypes()) {
        types.int32(oid == 0 ? PgTypes.TEXT : oid);
      }
      send('t', types);
      describeRows(prepared, new int[0]);
    } else if (kind == 'P') {
      Portal portal = portals.get(name);
      if (portal == null) {
        throw new PgException("34000", "portal \"" + name + "\" does not exist");
      }
      describeRows(portal.prepared, portal.resultFormats);
    } else {
      throw PgException.violation("invalid DESCRIBE message subtype " + kind);
    }
  }

  private void describeRows(Prepared prepared, int[] formats) throws IOException {
    Result columns = prepared.statement() == null ? null : database.describe(prepared.statement());
    if (columns == null || columns.columns().isEmpty()) {
      send('n', new Buf());
    } else {
      sendRowDescription(columns, formats);
    }
  }

  private void execute(Reader message) throws IOException {
    String name = message.cstr();
    int maxRows = message.int32();
    message.finish();
    Portal portal = portals.get(name);
    if (portal == null) {
      throw new PgException("34000", "portal \"" + name + "\" does not exist");
    }
    Prepared prepared = portal.prepared;
    if (prepared.fixedTag() != null) {
      complete(prepared.fixedTag());
    } else if (prepared.statement() == null) {
      send('I', new Buf());
    } else {
      if (portal.result == null) {
        portal.result =
            database.execute(prepared.statement(), prepared.placeholders().arrange(portal.values));
      }
      int limit = maxRows <= 0 ? Integer.MAX_VALUE : maxRows;
      portal.sent =
          sendResult(
              prepared.statement(), portal.result, portal.resultFormats, portal.sent, limit, false);
    }
  }

  private void close(Reader message) throws IOException {
    int kind = message.byteValue();
    String name = message.cstr();
    message.finish();
    if (kind == 'S') {
      statements.remove(name);
    } else if (kind == 'P') {
      portals.remove(name);
    } else {
      throw PgException.violation("invalid CLOSE message subtype " + kind);
    }
    send('3', new Buf());
  }

  // ---- results ----

  /**
   * Sends the rows of {@code result} from row {@code from} on, at most {@code limit} of them, and
   * then CommandComplete, or PortalSuspended if rows are left. Returns the number of rows sent so
   * far. A result without columns only gets its CommandComplete. The simple query protocol also
   * sends the column descriptions ({@code header}); the extended protocol sent them for Describe.
   */
  private int sendResult(
      Statement statement, Result result, int[] formats, int from, int limit, boolean header)
      throws IOException {
    if (result.columns().isEmpty()) {
      complete(CommandTags.of(statement, result));
      return 0;
    }
    checkFormatCount(formats, result.columns().size());
    if (header) {
      sendRowDescription(result, formats);
    }
    int end = (int) Math.min((long) from + limit, result.rows().size());
    for (int r = from; r < end; r++) {
      sendRow(result, result.rows().get(r), formats);
    }
    if (end < result.rows().size()) {
      send('s', new Buf());
    } else {
      complete(CommandTags.of(statement, result));
    }
    return end;
  }

  private void sendRowDescription(Result result, int[] formats) throws IOException {
    checkFormatCount(formats, result.columns().size());
    Buf fields = new Buf().int16(result.columns().size());
    for (int c = 0; c < result.columns().size(); c++) {
      fields
          .cstr(result.columns().get(c))
          .int32(0)
          .int16(0)
          .int32(PgTypes.oid(result.types().get(c)))
          .int16(PgTypes.length(result.types().get(c)))
          .int32(-1)
          .int16(format(formats, c));
    }
    send('T', fields);
  }

  private void sendRow(Result result, Object[] row, int[] formats) throws IOException {
    Buf data = new Buf().int16(row.length);
    for (int c = 0; c < row.length; c++) {
      if (row[c] == null) {
        data.int32(-1);
      } else {
        byte[] value = PgTypes.encode(row[c], format(formats, c));
        data.int32(value.length).bytes(value);
      }
    }
    send('D', data);
  }

  private void complete(String tag) throws IOException {
    send('C', new Buf().cstr(tag));
  }

  // ---- output ----

  private void readyForQuery() throws IOException {
    send('Z', new Buf().byteValue(database.hasOpenTransaction() ? 'T' : 'I'));
  }

  private void sendError(String severity, PgException error) throws IOException {
    Buf fields = new Buf();
    fields.byteValue('S').cstr(severity);
    fields.byteValue('V').cstr(severity);
    fields.byteValue('C').cstr(error.state());
    fields.byteValue('M').cstr(error.getMessage() == null ? "error" : error.getMessage());
    fields.byteValue(0);
    send('E', fields);
  }

  private void send(char type, Buf body) throws IOException {
    out.write(type);
    int length = body.size() + 4;
    out.write(
        new byte[] {
          (byte) (length >> 24), (byte) (length >> 16), (byte) (length >> 8), (byte) length
        });
    out.write(body.array(), 0, body.size());
  }
}
