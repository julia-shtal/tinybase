package dev.tinybase.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.storage.btree.BTree;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransactionTest {

  @TempDir Path dir;

  private Path file;
  private Path walFile;
  private Pager pager;
  private Wal wal;
  private BufferPool pool;

  /** Opens the database the way the engine does, recovering first. */
  private void open(int frames, long checkpointBytes) {
    file = dir.resolve("tx.tbdb");
    walFile = dir.resolve("tx.tbdb-wal");
    pager = Pager.open(file, walFile);
    wal = Wal.open(walFile, true);
    pool = new BufferPool(pager, frames);
    pool.attachWal(wal, checkpointBytes);
  }

  private void open() {
    open(32, Long.MAX_VALUE);
  }

  /** Simulates a crash: nothing is flushed and the pool is lost; the log stays as it is. */
  private void crash() {
    wal.close();
    pager.close();
  }

  private void cleanShutdown() {
    pool.checkpoint();
    wal.close();
    pager.close();
  }

  @AfterEach
  void tearDown() {
    pager.close();
  }

  private int newPage(byte value) {
    try (PinnedPage page = pool.allocate(PageType.DATA)) {
      page.buffer().put(PageLayout.HEADER_SIZE, value);
      page.markDirty();
      return page.pageId();
    }
  }

  private byte read(int pageId) {
    try (PinnedPage page = pool.fetch(pageId)) {
      return page.buffer().get(PageLayout.HEADER_SIZE);
    }
  }

  private void write(int pageId, byte value) {
    try (PinnedPage page = pool.fetch(pageId)) {
      page.buffer().put(PageLayout.HEADER_SIZE, value);
      page.markDirty();
    }
  }

  @Test
  void changesOutsideATransactionAreRejected() {
    open();

    assertThatThrownBy(() -> pool.allocate(PageType.DATA))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("inside a transaction");
    assertThatThrownBy(() -> pool.commit()).isInstanceOf(IllegalStateException.class);
    pool.begin();
    assertThatThrownBy(() -> pool.begin()).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> pool.flushAll()).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void committedPagesSurviveACrash() {
    open();
    pool.begin();
    int a = newPage((byte) 11);
    int b = newPage((byte) 22);
    pool.commit();
    crash();

    open();

    assertThat(read(a)).isEqualTo((byte) 11);
    assertThat(read(b)).isEqualTo((byte) 22);
    assertThat(pager.pageCount()).isEqualTo(3);
  }

  @Test
  void uncommittedChangesVanishInACrash() {
    open();
    pool.begin();
    int a = newPage((byte) 1);
    pool.commit();
    pool.begin();
    write(a, (byte) 2);
    int b = newPage((byte) 3);
    assertThat(b).isGreaterThan(a);
    crash();

    open();

    assertThat(read(a)).isEqualTo((byte) 1);
    assertThat(pager.pageCount()).isEqualTo(2);
  }

  @Test
  void rollbackRestoresPagesHeaderAndFreeList() {
    open();
    pool.begin();
    int a = newPage((byte) 1);
    int b = newPage((byte) 2);
    pool.commit();
    pool.begin();
    pool.free(b);
    pool.commit();
    int pagesBefore = pager.pageCount();
    int freeBefore = pager.freePageCount();

    pool.begin();
    write(a, (byte) 9);
    int reused = newPage((byte) 7);
    int fresh = newPage((byte) 8);
    pager.setCatalogRoot(a);
    pool.rollback();

    assertThat(reused).isEqualTo(b);
    assertThat(fresh).isEqualTo(pagesBefore);
    assertThat(read(a)).isEqualTo((byte) 1);
    assertThat(pager.pageCount()).isEqualTo(pagesBefore);
    assertThat(pager.freePageCount()).isEqualTo(freeBefore);
    assertThat(pager.catalogRoot()).isZero();
  }

  @Test
  void rollbackKeepsEarlierCommittedChangesThatWereNotFlushedYet() {
    open();
    pool.begin();
    int a = newPage((byte) 1);
    pool.commit();
    pool.begin();
    write(a, (byte) 2);
    pool.commit();

    pool.begin();
    write(a, (byte) 3);
    pool.rollback();

    assertThat(read(a)).isEqualTo((byte) 2);
    crash();
    open();
    assertThat(read(a)).isEqualTo((byte) 2);
  }

  @Test
  void aTransactionCannotChangeMorePagesThanThePoolHolds() {
    open(16, Long.MAX_VALUE);
    pool.begin();

    assertThatThrownBy(
            () -> {
              for (int i = 0; i < 40; i++) {
                newPage((byte) i);
              }
            })
        .isInstanceOf(BufferPoolExhaustedException.class);
    pool.rollback();

    assertThat(pager.pageCount()).isEqualTo(1);
    pool.begin();
    newPage((byte) 1);
    pool.commit();
  }

  @Test
  void committedPagesMayBeEvictedAfterTheCommit() {
    open(16, Long.MAX_VALUE);
    int[] ids = new int[100];
    for (int i = 0; i < ids.length; i++) {
      pool.begin();
      ids[i] = newPage((byte) i);
      pool.commit();
    }

    for (int i = 0; i < ids.length; i++) {
      assertThat(read(ids[i])).isEqualTo((byte) i);
    }
    crash();
    open();
    for (int i = 0; i < ids.length; i++) {
      assertThat(read(ids[i])).isEqualTo((byte) i);
    }
  }

  @Test
  void checkpointEmptiesTheLogAndKeepsTheData() {
    open();
    pool.begin();
    int a = newPage((byte) 5);
    pool.commit();
    assertThat(wal.size()).isGreaterThan(16);

    pool.checkpoint();

    assertThat(wal.size()).isEqualTo(16);
    crash();
    open();
    assertThat(read(a)).isEqualTo((byte) 5);
  }

  @Test
  void theLogCheckpointsItselfWhenItGrowsTooLarge() {
    open(32, 2_000);

    for (int i = 0; i < 50; i++) {
      pool.begin();
      newPage((byte) i);
      pool.commit();
    }

    assertThat(pool.checkpoints()).isPositive();
    assertThat(wal.size()).isLessThan(8_000);
  }

  @Test
  void tornTailOfTheLogLosesOnlyTheLastTransaction() throws IOException {
    open();
    pool.begin();
    int a = newPage((byte) 1);
    pool.commit();
    long afterFirst = wal.size();
    pool.begin();
    write(a, (byte) 2);
    pool.commit();
    long afterSecond = wal.size();
    crash();
    try (FileChannel channel = FileChannel.open(walFile, StandardOpenOption.WRITE)) {
      channel.truncate(afterSecond - 3);
    }

    open();

    assertThat(afterSecond).isGreaterThan(afterFirst);
    assertThat(read(a)).isEqualTo((byte) 1);
  }

  @Test
  void aDamagedRecordEndsTheReplay() throws IOException {
    open();
    pool.begin();
    int a = newPage((byte) 1);
    pool.commit();
    long afterFirst = wal.size();
    pool.begin();
    write(a, (byte) 2);
    pool.commit();
    crash();
    byte[] log = Files.readAllBytes(walFile);
    log[(int) afterFirst + 12] ^= 0x55;
    Files.write(walFile, log);

    open();

    assertThat(read(a)).isEqualTo((byte) 1);
  }

  @Test
  void recoveryIsRepeatableWhenItIsInterrupted() throws IOException {
    open();
    pool.begin();
    int a = newPage((byte) 1);
    pool.commit();
    pool.begin();
    write(a, (byte) 2);
    pool.commit();
    crash();
    byte[] log = Files.readAllBytes(walFile);

    open();
    crash();
    Files.write(walFile, log);
    open();

    assertThat(read(a)).isEqualTo((byte) 2);
  }

  @Test
  void aTreeSurvivesCrashesBetweenRandomTransactions() {
    open(32, 100_000);
    pool.begin();
    int root = BTree.create(pool).rootPageId();
    pool.commit();
    TreeMap<Integer, Integer> model = new TreeMap<>();
    Random random = new Random(42);

    for (int round = 0; round < 25; round++) {
      BTree tree = BTree.open(pool, root);
      for (int tx = 0; tx < 8; tx++) {
        pool.begin();
        TreeMap<Integer, Integer> expected = new TreeMap<>(model);
        for (int op = 0; op < 40; op++) {
          int key = random.nextInt(600);
          if (random.nextInt(3) == 0) {
            tree.delete(key(key));
            expected.remove(key);
          } else {
            int length = random.nextInt(10) == 0 ? 2000 : 20;
            tree.put(key(key), new byte[length]);
            expected.put(key, length);
          }
        }
        if (random.nextInt(4) == 0) {
          pool.rollback();
          tree = BTree.open(pool, root);
        } else {
          pool.commit();
          model = expected;
        }
      }
      crash();
      open(32, 100_000);
      BTree reopened = BTree.open(pool, root);
      reopened.verify();
      TreeMap<Integer, Integer> actual = new TreeMap<>();
      var cursor = reopened.scan();
      while (cursor.next()) {
        actual.put(java.nio.ByteBuffer.wrap(cursor.key()).getInt(), cursor.value().length);
      }
      assertThat(actual).isEqualTo(model);
    }
    cleanShutdown();
  }

  private static byte[] key(int i) {
    return java.nio.ByteBuffer.allocate(4).putInt(i).array();
  }
}
