package dev.tinybase.pg;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tinybase.api.Database;
import dev.tinybase.pg.RawClient.Message;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The protocol as bytes on a socket: what is sent for each message, and what is refused. */
@Timeout(60)
class PgProtocolTest {

  @TempDir Path dir;

  private Database database;
  private PgServer server;

  @BeforeEach
  void start() throws IOException {
    database = Database.open(dir.resolve("proto.tbdb"));
    server = PgServer.start(database, InetAddress.getLoopbackAddress(), 0);
  }

  @AfterEach
  void stop() {
    server.close();
    database.close();
  }

  private RawClient connect() throws IOException {
    return RawClient.connect(server.port());
  }

  private static List<String> texts(List<Message> messages, char type) {
    return messages.stream().filter(m -> m.type() == type).map(Message::text).toList();
  }

  // ---- startup ----

  @Test
  void startupSendsAuthenticationOkParametersKeyDataAndReady() throws IOException {
    try (RawClient client = new RawClient(server.port())) {
      client.startup(3, 0, "user", "test");
      List<Message> messages = client.readUntilReady();
      assertThat(messages.get(0).type()).isEqualTo('R');
      assertThat(messages.get(0).reader().int32()).isZero();
      assertThat(RawClient.types(messages)).isEqualTo("RSSSSSSSSKZ");
      assertThat(texts(messages, 'S')).contains("server_version", "client_encoding", "DateStyle");
      assertThat(messages.get(messages.size() - 1).body()).containsExactly((byte) 'I');
    }
  }

  @Test
  void sslAndEncryptionRequestsAreDeclinedWithASingleN() throws IOException {
    for (int code : new int[] {80877103, 80877104}) {
      try (RawClient client = new RawClient(server.port())) {
        client.raw(new Buf().int32(8).int32(code));
        assertThat(client.readRawByte()).isEqualTo('N');
        client.startup(3, 0, "user", "test");
        assertThat(RawClient.types(client.readUntilReady())).endsWith("KZ");
      }
    }
  }

  @Test
  void aNewerMinorVersionOrProtocolOptionGetsANegotiationMessage() throws IOException {
    try (RawClient client = new RawClient(server.port())) {
      client.startup(3, 2, "user", "test", "_pq_.something", "1");
      List<Message> messages = client.readUntilReady();
      assertThat(messages.get(0).type()).isEqualTo('v');
      Reader reader = messages.get(0).reader();
      assertThat(reader.int32()).isZero();
      assertThat(reader.int32()).isEqualTo(1);
      assertThat(reader.cstr()).isEqualTo("_pq_.something");
      assertThat(RawClient.types(messages)).endsWith("KZ");
    }
  }

  @Test
  void anOldProtocolVersionIsRefusedWithAFatalError() throws IOException {
    try (RawClient client = new RawClient(server.port())) {
      client.startup(2, 0, "user", "test");
      Message error = client.read();
      assertThat(error.type()).isEqualTo('E');
      assertThat(error.field('S')).isEqualTo("FATAL");
      assertThat(error.field('C')).isEqualTo("0A000");
      assertThat(client.read()).isNull();
    }
  }

  @Test
  void aBadStartupLengthIsRefused() throws IOException {
    try (RawClient client = new RawClient(server.port())) {
      client.raw(new Buf().int32(3).int32(196608));
      Message error = client.read();
      assertThat(error.field('C')).isEqualTo("08P01");
      assertThat(client.read()).isNull();
    }
  }

  @Test
  void aCancelRequestIsAnsweredWithNothing() throws IOException {
    try (RawClient client = new RawClient(server.port())) {
      client.raw(new Buf().int32(16).int32(80877102).int32(1).int32(2));
      assertThat(client.read()).isNull();
    }
  }

  // ---- simple queries ----

  @Test
  void simpleQueriesReturnRowsAndCommandTags() throws IOException {
    try (RawClient client = connect()) {
      assertThat(texts(client.simple("CREATE TABLE t (a INT, b TEXT, c BOOL, d DOUBLE)"), 'C'))
          .containsExactly("CREATE TABLE");
      assertThat(
              texts(
                  client.simple("INSERT INTO t VALUES (1, 'x', TRUE, 1.5), (2, NULL, FALSE, NULL)"),
                  'C'))
          .containsExactly("INSERT 0 2");

      List<Message> rows = client.simple("SELECT a, b, c, d FROM t ORDER BY a");
      assertThat(RawClient.types(rows)).isEqualTo("TDDCZ");
      Reader description = rows.get(0).reader();
      assertThat(description.int16()).isEqualTo(4);
      List<String> names = new ArrayList<>();
      List<Integer> oids = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        names.add(description.cstr());
        description.int32();
        description.int16();
        oids.add(description.int32());
        description.int16();
        description.int32();
        assertThat(description.int16()).isZero();
      }
      assertThat(names).containsExactly("a", "b", "c", "d");
      assertThat(oids).containsExactly(20, 25, 16, 701);
      assertThat(RawClient.row(rows.get(1))).containsExactly("1", "x", "t", "1.5");
      assertThat(RawClient.row(rows.get(2))).containsExactly("2", null, "f", null);
      assertThat(rows.get(3).text()).isEqualTo("SELECT 2");

      assertThat(texts(client.simple("UPDATE t SET a = a + 10"), 'C')).containsExactly("UPDATE 2");
      assertThat(texts(client.simple("DELETE FROM t WHERE a = 11"), 'C'))
          .containsExactly("DELETE 1");
      assertThat(texts(client.simple("CREATE INDEX i ON t (a)"), 'C'))
          .containsExactly("CREATE INDEX");
      assertThat(texts(client.simple("ANALYZE"), 'C')).containsExactly("ANALYZE");
      assertThat(texts(client.simple("EXPLAIN SELECT a FROM t"), 'C')).containsExactly("EXPLAIN");
      assertThat(texts(client.simple("DROP INDEX i"), 'C')).containsExactly("DROP INDEX");
      assertThat(texts(client.simple("DROP TABLE t"), 'C')).containsExactly("DROP TABLE");
    }
  }

  @Test
  void severalStatementsInOneQueryAnswerInOrderWithOneReady() throws IOException {
    try (RawClient client = connect()) {
      List<Message> messages =
          client.simple("CREATE TABLE t (a INT); INSERT INTO t VALUES (1); SELECT a FROM t");
      assertThat(RawClient.types(messages)).isEqualTo("CCTDCZ");
      assertThat(texts(messages, 'C')).containsExactly("CREATE TABLE", "INSERT 0 1", "SELECT 1");
    }
  }

  @Test
  void emptyQueriesGetEmptyQueryResponse() throws IOException {
    try (RawClient client = connect()) {
      assertThat(RawClient.types(client.simple(""))).isEqualTo("IZ");
      assertThat(RawClient.types(client.simple(" ; "))).isEqualTo("IZ");
    }
  }

  @Test
  void aSyntaxErrorFailsTheQueryAndKeepsTheConnection() throws IOException {
    try (RawClient client = connect()) {
      List<Message> messages = client.simple("SELEC 1");
      assertThat(RawClient.types(messages)).isEqualTo("EZ");
      assertThat(messages.get(0).field('S')).isEqualTo("ERROR");
      assertThat(messages.get(0).field('C')).isEqualTo("42601");
      assertThat(messages.get(0).field('M')).isNotBlank();

      assertThat(RawClient.types(client.simple("SELECT 1"))).isEqualTo("TDCZ");
    }
  }

  @Test
  void aSyntaxErrorLateInAScriptRunsNothing() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (a INT)");
      assertThat(RawClient.types(client.simple("INSERT INTO t VALUES (1); SELEC"))).isEqualTo("EZ");
      assertThat(RawClient.row(client.simple("SELECT COUNT(*) FROM t").get(1)))
          .containsExactly("0");
    }
  }

  @Test
  void aRuntimeErrorStopsTheScriptAfterTheStatementsThatRan() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (id INT PRIMARY KEY)");
      List<Message> messages =
          client.simple(
              "INSERT INTO t VALUES (1); INSERT INTO t VALUES (1); INSERT INTO t VALUES (2)");
      assertThat(RawClient.types(messages)).isEqualTo("CEZ");
      assertThat(messages.get(1).field('C')).isEqualTo("23000");
      assertThat(RawClient.row(client.simple("SELECT COUNT(*) FROM t").get(1)))
          .containsExactly("1");
    }
  }

  @Test
  void unknownTablesAreReportedAsErrors() throws IOException {
    try (RawClient client = connect()) {
      List<Message> messages = client.simple("SELECT * FROM missing");
      assertThat(messages.get(0).field('C')).isEqualTo("42000");
    }
  }

  @Test
  void beginReadOnlyIsTaggedBeginAndKeepsTheSnapshot() throws IOException {
    try (RawClient client = connect();
        RawClient other = connect()) {
      client.simple("CREATE TABLE t (id INT PRIMARY KEY)");
      client.simple("INSERT INTO t VALUES (1)");
      List<Message> begin = client.simple("BEGIN READ ONLY");
      assertThat(texts(begin, 'C')).containsExactly("BEGIN");
      assertThat(status(begin)).isEqualTo('T');
      other.simple("INSERT INTO t VALUES (2)");
      assertThat(RawClient.row(client.simple("SELECT COUNT(*) FROM t").get(1)))
          .containsExactly("1");
      assertThat(status(client.simple("COMMIT"))).isEqualTo('I');
      assertThat(RawClient.row(client.simple("SELECT COUNT(*) FROM t").get(1)))
          .containsExactly("2");
    }
  }

  @Test
  void transactionStatusIsReportedInReadyForQuery() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (id INT PRIMARY KEY)");
      assertThat(status(client.simple("BEGIN"))).isEqualTo('T');
      assertThat(status(client.simple("INSERT INTO t VALUES (1)"))).isEqualTo('T');
      assertThat(status(client.simple("INSERT INTO t VALUES (1)"))).isEqualTo('T');
      assertThat(status(client.simple("ROLLBACK"))).isEqualTo('I');
      assertThat(RawClient.row(client.simple("SELECT COUNT(*) FROM t").get(1)))
          .containsExactly("0");
      assertThat(status(client.simple("BEGIN"))).isEqualTo('T');
      client.simple("INSERT INTO t VALUES (1)");
      assertThat(status(client.simple("COMMIT"))).isEqualTo('I');
      assertThat(RawClient.row(client.simple("SELECT COUNT(*) FROM t").get(1)))
          .containsExactly("1");
    }
  }

  private static char status(List<Message> messages) {
    return (char) messages.get(messages.size() - 1).body()[0];
  }

  @Test
  void disconnectingRollsBackAnOpenTransaction() throws Exception {
    try (RawClient setup = connect()) {
      setup.simple("CREATE TABLE t (a INT)");
    }
    RawClient client = connect();
    client.simple("BEGIN");
    client.simple("INSERT INTO t VALUES (1)");
    client.close();
    try (RawClient other = connect()) {
      // waits for the write lock until the first session has rolled back
      assertThat(RawClient.row(other.simple("SELECT COUNT(*) FROM t").get(1))).containsExactly("0");
      assertThat(RawClient.types(other.simple("INSERT INTO t VALUES (2)"))).isEqualTo("CZ");
    }
  }

  @Test
  void setCommandsAreAcknowledgedAndIgnored() throws IOException {
    try (RawClient client = connect()) {
      assertThat(texts(client.simple("SET extra_float_digits = 3"), 'C')).containsExactly("SET");
      assertThat(texts(client.simple("set application_name to 'x';"), 'C')).containsExactly("SET");
      assertThat(texts(client.simple("RESET ALL"), 'C')).containsExactly("RESET");
    }
  }

  // ---- extended protocol ----

  @Test
  void parseBindDescribeExecuteSyncAnswersEachStep() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (a INT, b TEXT)");
      client.simple("INSERT INTO t VALUES (1, 'one'), (2, 'two')");

      client.parse("", "SELECT b, a FROM t WHERE a = $1", 20);
      client.bindText("", "", new String[] {"2"});
      client.describe('P', "");
      client.execute("", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("12TDCZ");
      assertThat(RawClient.row(messages.get(3))).containsExactly("two", "2");
      assertThat(messages.get(4).text()).isEqualTo("SELECT 1");
    }
  }

  @Test
  void describingAStatementListsParameterTypesAndColumns() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (a INT, b TEXT)");
      client.parse("s", "SELECT a FROM t WHERE a > $1 AND b = $2", 20);
      client.describe('S', "s");
      client.parse("ins", "INSERT INTO t VALUES ($1, $2)");
      client.describe('S', "ins");
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("1tT1tnZ");
      Reader types = messages.get(1).reader();
      assertThat(types.int16()).isEqualTo(2);
      assertThat(types.int32()).isEqualTo(20);
      assertThat(types.int32()).isEqualTo(25);
    }
  }

  @Test
  void parametersMayBeUsedTwiceAndOutOfOrder() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (a INT, b INT)");
      client.simple("INSERT INTO t VALUES (1, 2), (2, 1), (3, 3)");
      client.parse("", "SELECT a FROM t WHERE b = $1 AND a = $2 OR a = $1 ORDER BY a", 20, 20);
      client.bindText("", "", new String[] {"3", "9"});
      client.execute("", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("12DCZ");
      assertThat(RawClient.row(messages.get(2))).containsExactly("3");
    }
  }

  @Test
  void executeWithARowLimitSuspendsThePortalUntilTheNextExecute() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (a INT)");
      client.simple("INSERT INTO t VALUES (1), (2), (3), (4), (5)");
      client.parse("", "SELECT a FROM t ORDER BY a");
      client.bindText("", "", new String[0]);
      client.execute("", 2);
      client.execute("", 2);
      client.execute("", 2);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("12DDsDDsDCZ");
      assertThat(RawClient.row(messages.get(8))).containsExactly("5");
      assertThat(messages.get(9).text()).isEqualTo("SELECT 5");
    }
  }

  @Test
  void anErrorSkipsMessagesUntilSync() throws IOException {
    try (RawClient client = connect()) {
      client.parse("bad", "SELEC");
      client.parse("good", "SELECT 1");
      client.bindText("", "good", new String[0]);
      client.execute("", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("EZ");
      assertThat(messages.get(0).field('C')).isEqualTo("42601");

      client.parse("good", "SELECT 1");
      client.bindText("", "good", new String[0]);
      client.execute("", 0);
      client.sync();
      assertThat(RawClient.types(client.readUntilReady())).isEqualTo("12DCZ");
    }
  }

  @Test
  void unknownStatementsPortalsAndDuplicatesAreErrors() throws IOException {
    try (RawClient client = connect()) {
      client.bindText("", "nope", new String[0]);
      client.sync();
      assertThat(client.readUntilReady().get(0).field('C')).isEqualTo("26000");

      client.execute("nope", 0);
      client.sync();
      assertThat(client.readUntilReady().get(0).field('C')).isEqualTo("34000");

      client.describe('P', "nope");
      client.sync();
      assertThat(client.readUntilReady().get(0).field('C')).isEqualTo("34000");

      client.describe('S', "nope");
      client.sync();
      assertThat(client.readUntilReady().get(0).field('C')).isEqualTo("26000");

      client.parse("s", "SELECT 1");
      client.parse("s", "SELECT 2");
      client.sync();
      assertThat(RawClient.types(client.readUntilReady())).isEqualTo("1EZ");

      client.bindText("p", "s", new String[0]);
      client.bindText("p", "s", new String[0]);
      client.sync();
      assertThat(RawClient.types(client.readUntilReady())).isEqualTo("2EZ");
    }
  }

  @Test
  void bindChecksTheNumberOfParameters() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "SELECT $1", 20);
      client.bindText("", "", new String[] {"1", "2"});
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(messages.get(1).field('C')).isEqualTo("08P01");
      assertThat(messages.get(1).field('M')).contains("supplies 2 parameters");
    }
  }

  @Test
  void badParameterTextIsAnInvalidTextRepresentationError() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "SELECT $1", 20);
      client.bindText("", "", new String[] {"abc"});
      client.sync();
      assertThat(client.readUntilReady().get(1).field('C')).isEqualTo("22P02");
    }
  }

  @Test
  void closeForgetsStatementsAndPortals() throws IOException {
    try (RawClient client = connect()) {
      client.parse("s", "SELECT 1");
      client.bindText("p", "s", new String[0]);
      client.close('P', "p");
      client.close('S', "s");
      client.close('S', "never existed");
      client.execute("p", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("12333EZ");
    }
  }

  @Test
  void anEmptyStatementAnswersEmptyQueryResponse() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "");
      client.bindText("", "", new String[0]);
      client.describe('P', "");
      client.execute("", 0);
      client.sync();
      assertThat(RawClient.types(client.readUntilReady())).isEqualTo("12nIZ");
    }
  }

  @Test
  void setInsideTheExtendedProtocolIsAcknowledged() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "SET extra_float_digits = 3");
      client.bindText("", "", new String[0]);
      client.execute("", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(messages.get(2).text()).isEqualTo("SET");
    }
  }

  @Test
  void binaryParametersAndResultsAreSupported() throws IOException {
    try (RawClient client = connect()) {
      client.simple("CREATE TABLE t (i INT, d DOUBLE, b BOOL, s TEXT)");
      client.parse("", "INSERT INTO t VALUES ($1, $2, $3, $4)", 23, 701, 16, 25);
      Buf bind = new Buf().cstr("").cstr("").int16(4).int16(1).int16(1).int16(1).int16(0);
      bind.int16(4);
      bind.int32(4).int32(7);
      bind.int32(8).int64(Double.doubleToLongBits(2.5));
      bind.int32(1).byteValue(1);
      bind.int32(2).bytes(new byte[] {'h', 'i'});
      bind.int16(0);
      client.send('B', bind);
      client.execute("", 0);
      client.parse("q", "SELECT i, d, b, s FROM t");
      Buf select = new Buf().cstr("").cstr("q").int16(0).int16(0).int16(1).int16(1);
      client.send('B', select);
      client.execute("", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("12C12DCZ");
      Reader row = messages.get(5).reader();
      assertThat(row.int16()).isEqualTo(4);
      assertThat(row.int32()).isEqualTo(8);
      assertThat(ByteBuffer.wrap(row.bytes(8)).getLong()).isEqualTo(7L);
      assertThat(row.int32()).isEqualTo(8);
      assertThat(ByteBuffer.wrap(row.bytes(8)).getDouble()).isEqualTo(2.5);
      assertThat(row.int32()).isEqualTo(1);
      assertThat(row.bytes(1)).containsExactly((byte) 1);
      assertThat(row.int32()).isEqualTo(2);
      assertThat(new String(row.bytes(2))).isEqualTo("hi");
    }
  }

  @Test
  void mixedFormatCodesApplyPerColumn() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "SELECT 7, 'x'");
      Buf bind = new Buf().cstr("").cstr("").int16(0).int16(0).int16(2).int16(1).int16(0);
      client.send('B', bind);
      client.execute("", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      Reader row = messages.get(2).reader();
      assertThat(row.int16()).isEqualTo(2);
      assertThat(row.int32()).isEqualTo(8);
      assertThat(ByteBuffer.wrap(row.bytes(8)).getLong()).isEqualTo(7L);
      assertThat(row.int32()).isEqualTo(1);
      assertThat(new String(row.bytes(1))).isEqualTo("x");
    }
  }

  // ---- malformed input ----

  @Test
  void aWrongNumberOfFormatCodesIsAnError() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "SELECT $1", 20);
      client.send(
          'B',
          new Buf()
              .cstr("")
              .cstr("")
              .int16(2)
              .int16(0)
              .int16(0)
              .int16(1)
              .int32(1)
              .byteValue('1')
              .int16(0));
      client.sync();
      assertThat(client.readUntilReady().get(1).field('C')).isEqualTo("08P01");

      client.parse("", "SELECT 1");
      client.send('B', new Buf().cstr("").cstr("").int16(0).int16(0).int16(2).int16(0).int16(1));
      client.execute("", 0);
      client.sync();
      List<Message> messages = client.readUntilReady();
      assertThat(RawClient.types(messages)).isEqualTo("12EZ");
      assertThat(messages.get(2).field('C')).isEqualTo("08P01");
    }
  }

  @Test
  void anUnknownMessageTypeEndsTheConnectionWithAFatalError() throws IOException {
    try (RawClient client = connect()) {
      client.send('z', new Buf());
      Message error = client.read();
      assertThat(error.field('S')).isEqualTo("FATAL");
      assertThat(error.field('C')).isEqualTo("08P01");
      assertThat(client.read()).isNull();
    }
  }

  @Test
  void anOversizedOrNegativeLengthEndsTheConnection() throws IOException {
    try (RawClient client = connect()) {
      client.raw(new Buf().byteValue('Q').int32(Integer.MAX_VALUE));
      assertThat(client.read().field('C')).isEqualTo("08P01");
      assertThat(client.read()).isNull();
    }
    try (RawClient client = connect()) {
      client.raw(new Buf().byteValue('Q').int32(2));
      assertThat(client.read().field('C')).isEqualTo("08P01");
    }
  }

  @Test
  void aMessageShorterThanItsFieldsEndsTheConnection() throws IOException {
    try (RawClient client = connect()) {
      client.send('P', new Buf().cstr("s").cstr("SELECT 1").int16(3));
      assertThat(client.read().field('C')).isEqualTo("08P01");
      assertThat(client.read()).isNull();
    }
  }

  @Test
  void aMessageWithTrailingBytesEndsTheConnection() throws IOException {
    try (RawClient client = connect()) {
      client.send('S', new Buf().int32(1));
      assertThat(client.read().field('C')).isEqualTo("08P01");
    }
  }

  @Test
  void anUnterminatedStringEndsTheConnection() throws IOException {
    try (RawClient client = connect()) {
      client.send('Q', new Buf().bytes(new byte[] {'S', 'E'}));
      assertThat(client.read().field('C')).isEqualTo("08P01");
    }
  }

  @Test
  void anUnsupportedFormatCodeEndsTheConnection() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "SELECT 1");
      client.send('B', new Buf().cstr("").cstr("").int16(0).int16(0).int16(1).int16(7));
      client.execute("", 0);
      client.sync();
      assertThat(client.readUntilReady().get(1).field('C')).isEqualTo("08P01");
    }
  }

  @Test
  void terminateClosesTheConnection() throws IOException {
    try (RawClient client = connect()) {
      client.send('X', new Buf());
      assertThat(client.read()).isNull();
    }
  }

  @Test
  void flushSendsPendingAnswersWithoutASync() throws IOException {
    try (RawClient client = connect()) {
      client.parse("", "SELECT 1");
      client.send('H', new Buf());
      assertThat(client.read().type()).isEqualTo('1');
    }
  }

  // ---- limits ----

  @Test
  void connectionsBeyondTheLimitAreRefused() throws IOException {
    List<RawClient> clients = new ArrayList<>();
    try {
      for (int i = 0; i < PgServer.MAX_CONNECTIONS; i++) {
        clients.add(new RawClient(server.port()));
      }
      try (RawClient extra = new RawClient(server.port())) {
        Message error = extra.read();
        assertThat(error.type()).isEqualTo('E');
        assertThat(error.field('C')).isEqualTo("53300");
      }
    } finally {
      for (RawClient client : clients) {
        client.close();
      }
    }
  }

  @Test
  void closingTheServerDisconnectsClients() throws IOException {
    RawClient client = connect();
    server.close();
    assertThat(client.read()).isNull();
    client.close();
  }
}
