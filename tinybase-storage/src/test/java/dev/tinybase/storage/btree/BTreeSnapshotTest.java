package dev.tinybase.storage.btree;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.Pager;
import dev.tinybase.storage.Snapshot;
import dev.tinybase.storage.Wal;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BTreeSnapshotTest {

  @TempDir Path dir;

  private Pager pager;
  private Wal wal;
  private BufferPool pool;

  @BeforeEach
  void setUp() {
    Path file = dir.resolve("tree.tbdb");
    Path walFile = dir.resolve("tree.tbdb-wal");
    pager = Pager.open(file, walFile);
    wal = Wal.open(walFile, true);
    pool = new BufferPool(pager, 64);
    pool.attachWal(wal, Long.MAX_VALUE);
  }

  @AfterEach
  void tearDown() {
    wal.close();
    pager.close();
  }

  private static byte[] key(int i) {
    return ByteBuffer.allocate(4).putInt(i).array();
  }

  private BTree commitTree(int n) {
    pool.begin();
    BTree tree = BTree.create(pool);
    for (int i = 0; i < n; i++) {
      tree.put(key(i), key(i));
    }
    pool.commit();
    return tree;
  }

  private static int count(BTreeCursor c) {
    int n = 0;
    while (c.next()) {
      n++;
    }
    return n;
  }

  @Test
  void snapshotTreeKeepsTheOldContentWhileTheLiveTreeChanges() {
    BTree live = commitTree(1000);
    try (Snapshot snapshot = pool.openSnapshot()) {
      BTree old = BTree.openAt(snapshot, live.rootPageId());
      pool.begin();
      for (int i = 0; i < 1000; i += 2) {
        live.delete(key(i));
      }
      live.put(key(5000), "new".getBytes(UTF_8));
      pool.commit();

      assertThat(count(old.scan())).isEqualTo(1000);
      assertThat(old.get(key(5000))).isEmpty();
      assertThat(old.get(key(4))).isPresent();
      assertThat(count(live.scan())).isEqualTo(501);
    }
  }

  @Test
  void snapshotTreeReadsOverflowValues() {
    BTree live = commitTree(0);
    byte[] big = new byte[10_000];
    Arrays.fill(big, (byte) 7);
    pool.begin();
    live.put(key(1), big);
    pool.commit();
    try (Snapshot snapshot = pool.openSnapshot()) {
      BTree old = BTree.openAt(snapshot, live.rootPageId());
      pool.begin();
      live.put(key(1), new byte[] {1});
      pool.commit();

      assertThat(old.get(key(1))).contains(big);
    }
  }

  @Test
  void unverifiedSnapshotTreeReadsNoPageUntilUsed() {
    BTree live = commitTree(100);
    try (Snapshot snapshot = pool.openSnapshot()) {
      long reads = pool.hits() + pool.misses();
      BTree old = BTree.openAtUnverified(snapshot, live.rootPageId());
      assertThat(pool.hits() + pool.misses()).isEqualTo(reads);

      pool.begin();
      live.delete(key(7));
      pool.commit();

      assertThat(old.get(key(7))).isPresent();
      assertThat(count(old.scan())).isEqualTo(100);
      assertThatThrownBy(() -> old.put(key(9), new byte[0]))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void snapshotScanCopiesEachLeafOnce() {
    BTree live = commitTree(1000);
    try (Snapshot snapshot = pool.openSnapshot()) {
      BTree old = BTree.openAtUnverified(snapshot, live.rootPageId());
      long reads = pool.hits() + pool.misses();
      BTreeCursor cursor = old.scan();
      int seen = 0;
      int expected = 0;
      while (cursor.next()) {
        assertThat(cursor.key()).isEqualTo(key(expected++));
        seen++;
        if (seen == 500) {
          // A commit in the middle of the scan does not change what the cursor reads.
          pool.begin();
          live.delete(key(600));
          pool.commit();
        }
      }
      assertThat(seen).isEqualTo(1000);
      assertThat(pool.hits() + pool.misses() - reads).isLessThan(100);
    }
  }

  @Test
  void snapshotTreesRefuseWrites() {
    BTree live = commitTree(1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      BTree old = BTree.openAt(snapshot, live.rootPageId());
      assertThatThrownBy(() -> old.put(key(9), new byte[0]))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> old.delete(key(0))).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(old::destroy).isInstanceOf(IllegalStateException.class);
    }
  }
}
