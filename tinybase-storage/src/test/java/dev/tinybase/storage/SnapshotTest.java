package dev.tinybase.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotTest {

  private static final int OFFSET = PageLayout.HEADER_SIZE;

  @TempDir Path dir;

  private Pager pager;
  private Wal wal;
  private BufferPool pool;

  @BeforeEach
  void setUp() {
    Path file = dir.resolve("snap.tbdb");
    Path walFile = dir.resolve("snap.tbdb-wal");
    pager = Pager.open(file, walFile);
    wal = Wal.open(walFile, true);
    pool = new BufferPool(pager, 32);
    pool.attachWal(wal, Long.MAX_VALUE);
  }

  @AfterEach
  void tearDown() {
    wal.close();
    pager.close();
  }

  private int newCommittedPage(byte value) {
    pool.begin();
    int id;
    try (PinnedPage p = pool.allocate(PageType.BTREE_LEAF)) {
      id = p.pageId();
      p.buffer().put(OFFSET, value);
      p.markDirty();
    }
    pool.commit();
    return id;
  }

  private void write(int pageId, byte value) {
    try (PinnedPage p = pool.fetch(pageId)) {
      p.buffer().put(OFFSET, value);
      p.markDirty();
    }
  }

  private byte read(PageReader reader, int pageId) {
    try (PinnedPage p = reader.fetch(pageId)) {
      return p.buffer().get(OFFSET);
    }
  }

  @Test
  void snapshotKeepsReadingTheOldPageAfterACommit() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      pool.begin();
      write(page, (byte) 2);
      pool.commit();

      assertThat(read(snapshot, page)).isEqualTo((byte) 1);
      assertThat(read(pool, page)).isEqualTo((byte) 2);
    }
  }

  @Test
  void snapshotOpenedAfterTheCommitSeesTheNewPage() {
    int page = newCommittedPage((byte) 1);
    pool.begin();
    write(page, (byte) 2);
    pool.commit();
    try (Snapshot snapshot = pool.openSnapshot()) {
      assertThat(read(snapshot, page)).isEqualTo((byte) 2);
    }
  }

  @Test
  void snapshotNeverSeesTheChangesOfAnOpenTransaction() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      pool.begin();
      write(page, (byte) 2);

      assertThat(read(snapshot, page)).isEqualTo((byte) 1);

      pool.rollback();
    }
  }

  @Test
  void snapshotNeverSeesAPageTheWriterIsChangingBeforeItIsMarkedDirty() {
    int page = newCommittedPage((byte) 1);
    pool.begin();
    write(page, (byte) 2);
    pool.commit();
    pool.begin();
    try (PinnedPage p = pool.fetch(page);
        Snapshot snapshot = pool.openSnapshot()) {
      p.buffer().put(OFFSET, (byte) 3);

      assertThat(read(snapshot, page)).isEqualTo((byte) 2);

      p.markDirty();
      assertThat(read(snapshot, page)).isEqualTo((byte) 2);
    }
    pool.rollback();
  }

  @Test
  void snapshotReadsAPageFromTheFileWhenEveryFrameIsTakenByTheWriter() {
    int[] pages = new int[40];
    for (int i = 0; i < pages.length; i++) {
      pages[i] = newCommittedPage((byte) (i + 1));
    }
    try (Snapshot snapshot = pool.openSnapshot()) {
      pool.begin();
      assertThatThrownBy(
              () -> {
                for (int i = 0; i < 100; i++) {
                  try (PinnedPage p = pool.allocate(PageType.BTREE_LEAF)) {
                    p.buffer().put(OFFSET, (byte) 99);
                    p.markDirty();
                  }
                }
              })
          .isInstanceOf(BufferPoolExhaustedException.class);

      // every frame now holds a page the open transaction changed, so the first page is not cached
      assertThat(read(snapshot, pages[0])).isEqualTo((byte) 1);
      assertThat(read(snapshot, pages[39])).isEqualTo((byte) 40);

      pool.rollback();
    }
  }

  @Test
  void snapshotSeesTheOldestVersionAcrossSeveralCommits() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      for (byte value = 2; value <= 4; value++) {
        pool.begin();
        write(page, value);
        pool.commit();
      }
      assertThat(read(snapshot, page)).isEqualTo((byte) 1);
    }
  }

  @Test
  void versionsAreOnlyKeptWhileASnapshotIsOpen() {
    int page = newCommittedPage((byte) 1);
    pool.begin();
    write(page, (byte) 2);
    pool.commit();
    assertThat(pool.versionBytes()).isZero();

    Snapshot snapshot = pool.openSnapshot();
    pool.begin();
    write(page, (byte) 3);
    pool.commit();
    assertThat(pool.versionBytes()).isEqualTo(PageLayout.PAGE_SIZE);

    snapshot.close();
    assertThat(pool.versionBytes()).isZero();
  }

  @Test
  void snapshotReadsOfAnUnchangedPageShareOneCopyThatIsNotTheFrame() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot first = pool.openSnapshot();
        Snapshot second = pool.openSnapshot();
        PinnedPage a = first.fetch(page);
        PinnedPage b = second.fetch(page);
        PinnedPage live = pool.fetch(page)) {
      assertThat(a.buffer().array()).isSameAs(b.buffer().array());
      assertThat(a.buffer().array()).isNotSameAs(live.buffer().array());
    }
  }

  @Test
  void sharedCopyIsDroppedWhenTheWriterChangesThePage() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot before = pool.openSnapshot()) {
      assertThat(read(before, page)).isEqualTo((byte) 1);
      pool.begin();
      try (PinnedPage p = pool.fetch(page)) {
        p.buffer().put(OFFSET, (byte) 2);
        // Pinned in the transaction and not yet marked dirty: read from the file.
        assertThat(read(before, page)).isEqualTo((byte) 1);
        p.markDirty();
      }
      assertThat(read(before, page)).isEqualTo((byte) 1);
      pool.commit();

      assertThat(read(before, page)).isEqualTo((byte) 1);
      try (Snapshot after = pool.openSnapshot()) {
        assertThat(read(after, page)).isEqualTo((byte) 2);
      }
    }
    pool.checkpoint();
    try (Snapshot later = pool.openSnapshot()) {
      assertThat(read(later, page)).isEqualTo((byte) 2);
    }
  }

  @Test
  void sharedCopyIsDroppedWhenATransactionRollsBack() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      assertThat(read(snapshot, page)).isEqualTo((byte) 1);
      pool.begin();
      write(page, (byte) 5);
      assertThat(read(snapshot, page)).isEqualTo((byte) 1);
      pool.rollback();
      assertThat(read(snapshot, page)).isEqualTo((byte) 1);
      assertThat(read(pool, page)).isEqualTo((byte) 1);
    }
  }

  @Test
  void snapshotPagesAreReadOnly() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot();
        PinnedPage pinned = snapshot.fetch(page)) {
      assertThatThrownBy(pinned::markDirty).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void closingASnapshotTwiceIsHarmless() {
    Snapshot snapshot = pool.openSnapshot();
    snapshot.close();
    snapshot.close();
    assertThat(pool.openSnapshotCount()).isZero();
  }

  @Test
  void commitFailsWhenOldVersionsWouldExceedTheLimit() {
    pool.setMaxVersionBytes(PageLayout.PAGE_SIZE);
    int a = newCommittedPage((byte) 1);
    int b = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      pool.begin();
      write(a, (byte) 2);
      write(b, (byte) 2);

      assertThatThrownBy(pool::commit).isInstanceOf(VersionStoreFullException.class);
      pool.rollback();

      assertThat(read(snapshot, a)).isEqualTo((byte) 1);
      assertThat(read(pool, a)).isEqualTo((byte) 1);
    }
  }
}
