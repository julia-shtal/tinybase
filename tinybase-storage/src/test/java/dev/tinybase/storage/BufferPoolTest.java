package dev.tinybase.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BufferPoolTest {

  @TempDir Path dir;
  private Path file;
  private Pager pager;

  @BeforeEach
  void setUp() {
    file = dir.resolve("test.tbdb");
    pager = Pager.open(file);
  }

  @AfterEach
  void tearDown() {
    pager.close();
  }

  /** Allocates a page filled with {@code fill}, unpins it and returns its id. */
  private int newPage(BufferPool pool, int fill) {
    try (PinnedPage page = pool.allocate(PageType.DATA)) {
      write(page, fill);
      return page.pageId();
    }
  }

  private static void write(PinnedPage page, int fill) {
    for (int i = PageLayout.HEADER_SIZE; i < PageLayout.PAGE_SIZE; i++) {
      page.buffer().put(i, (byte) fill);
    }
    page.markDirty();
  }

  private static int firstPayloadByte(PinnedPage page) {
    return page.buffer().get(PageLayout.HEADER_SIZE);
  }

  @Test
  void secondFetchOfAPageIsAHit() {
    BufferPool pool = new BufferPool(pager, 4);
    int id = newPage(pool, 1);

    try (PinnedPage page = pool.fetch(id)) {
      assertThat(firstPayloadByte(page)).isEqualTo(1);
    }

    assertThat(pool.hits()).isEqualTo(1);
    assertThat(pool.misses()).isZero();
  }

  @Test
  void dirtyPagesAreWrittenBackWhenEvicted() {
    BufferPool pool = new BufferPool(pager, 2);
    int[] ids = new int[6];
    for (int i = 0; i < ids.length; i++) {
      ids[i] = newPage(pool, i + 10);
    }

    assertThat(pool.evictions()).isPositive();
    for (int i = 0; i < ids.length; i++) {
      try (PinnedPage page = pool.fetch(ids[i])) {
        assertThat(firstPayloadByte(page)).isEqualTo(i + 10);
      }
    }
  }

  @Test
  void cleanPagesAreNotWrittenBack() {
    BufferPool pool = new BufferPool(pager, 1);
    int id = newPage(pool, 5);
    pool.flushAll();
    try (PinnedPage page = pool.fetch(id)) {
      page.buffer().put(PageLayout.HEADER_SIZE, (byte) 99);
    }
    int other = newPage(pool, 6);

    try (PinnedPage page = pool.fetch(id)) {
      assertThat(firstPayloadByte(page)).isEqualTo(5);
    }
    assertThat(other).isNotEqualTo(id);
  }

  @Test
  void pinnedPagesAreNeverEvicted() {
    BufferPool pool = new BufferPool(pager, 2);
    int a = newPage(pool, 1);
    int b = newPage(pool, 2);
    int c = newPage(pool, 3);

    PinnedPage pinnedA = pool.fetch(a);
    PinnedPage pinnedB = pool.fetch(b);
    assertThat(pool.pinnedCount()).isEqualTo(2);
    assertThatThrownBy(() -> pool.fetch(c)).isInstanceOf(BufferPoolExhaustedException.class);

    pinnedB.close();
    try (PinnedPage page = pool.fetch(c)) {
      assertThat(firstPayloadByte(page)).isEqualTo(3);
    }
    assertThat(firstPayloadByte(pinnedA)).isEqualTo(1);
    pinnedA.close();
    assertThat(pool.pinnedCount()).isZero();
  }

  @Test
  void pagePinnedTwiceStaysResidentUntilBothHandlesAreClosed() {
    BufferPool pool = new BufferPool(pager, 1);
    int a = newPage(pool, 1);
    int b = newPage(pool, 2);

    PinnedPage first = pool.fetch(a);
    PinnedPage second = pool.fetch(a);
    first.close();
    assertThatThrownBy(() -> pool.fetch(b)).isInstanceOf(BufferPoolExhaustedException.class);
    second.close();
    try (PinnedPage page = pool.fetch(b)) {
      assertThat(page.pageId()).isEqualTo(b);
    }
  }

  @Test
  void clockGivesRecentlyUsedPagesASecondChance() {
    BufferPool loader = new BufferPool(pager, 8);
    int a = newPage(loader, 1);
    int b = newPage(loader, 2);
    int c = newPage(loader, 3);
    int d = newPage(loader, 4);
    int e = newPage(loader, 5);
    loader.flushAll();

    BufferPool pool = new BufferPool(pager, 3);
    for (int id : new int[] {a, b, c}) {
      pool.fetch(id).close();
    }
    pool.fetch(d).close(); // all reference bits are set: the sweep clears them and evicts a
    pool.fetch(b).close(); // b is referenced again
    pool.fetch(e).close(); // the hand skips b and evicts c

    assertThat(pool.evictions()).isEqualTo(2);
    long hits = pool.hits();
    pool.fetch(b).close();
    pool.fetch(d).close();
    pool.fetch(e).close();
    assertThat(pool.hits()).isEqualTo(hits + 3);
    long misses = pool.misses();
    pool.fetch(c).close();
    assertThat(pool.misses()).isEqualTo(misses + 1);
  }

  @Test
  void allocateReturnsAZeroedTypedDirtyPage() {
    BufferPool pool = new BufferPool(pager, 2);
    try (PinnedPage page = pool.allocate(PageType.DATA)) {
      assertThat(PageLayout.type(page.buffer())).isEqualTo(PageType.DATA);
      assertThat(PageLayout.lsn(page.buffer())).isZero();
      for (int i = PageLayout.HEADER_SIZE; i < PageLayout.PAGE_SIZE; i++) {
        assertThat(page.buffer().get(i)).isZero();
      }
    }
    pool.flushAll();
  }

  @Test
  void freedPageIsRecycledAsZeroedPage() {
    BufferPool pool = new BufferPool(pager, 2);
    int id = newPage(pool, 0x7F);
    pool.flushAll();

    pool.free(id);
    try (PinnedPage page = pool.allocate(PageType.DATA)) {
      assertThat(page.pageId()).isEqualTo(id);
      assertThat(firstPayloadByte(page)).isZero();
    }
    assertThat(pager.freePageCount()).isZero();
  }

  @Test
  void freeingAnUnflushedDirtyPageDoesNotWriteIt() {
    BufferPool pool = new BufferPool(pager, 2);
    int id = newPage(pool, 0x11);

    pool.free(id);
    pool.flushAll();

    assertThat(pager.freePageCount()).isEqualTo(1);
  }

  @Test
  void pinnedPageCannotBeFreed() {
    BufferPool pool = new BufferPool(pager, 2);
    try (PinnedPage page = pool.allocate(PageType.DATA)) {
      assertThatThrownBy(() -> pool.free(page.pageId())).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void closedHandleRejectsAccessAndDoubleCloseIsHarmless() {
    BufferPool pool = new BufferPool(pager, 2);
    PinnedPage page = pool.allocate(PageType.DATA);
    page.close();
    page.close();

    assertThat(pool.pinnedCount()).isZero();
    assertThatThrownBy(page::buffer).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(page::markDirty).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void flushAllMakesPagesVisibleToANewPager() {
    BufferPool pool = new BufferPool(pager, 4);
    int a = newPage(pool, 21);
    int b = newPage(pool, 22);
    pool.flushAll();
    pager.close();

    try (Pager reopened = Pager.open(file)) {
      BufferPool fresh = new BufferPool(reopened, 4);
      try (PinnedPage page = fresh.fetch(a)) {
        assertThat(firstPayloadByte(page)).isEqualTo(21);
      }
      try (PinnedPage page = fresh.fetch(b)) {
        assertThat(firstPayloadByte(page)).isEqualTo(22);
      }
    }
  }

  @Test
  void corruptPageFailsTheFetchAndLeavesThePoolUsable() throws IOException {
    BufferPool pool = new BufferPool(pager, 1);
    int bad = newPage(pool, 1);
    int good = newPage(pool, 2);
    pool.flushAll();
    pager.close();
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.wrap(new byte[] {0x55}), (long) bad * PageLayout.PAGE_SIZE + 100);
    }

    try (Pager reopened = Pager.open(file)) {
      BufferPool fresh = new BufferPool(reopened, 1);
      assertThatThrownBy(() -> fresh.fetch(bad)).isInstanceOf(CorruptPageException.class);
      try (PinnedPage page = fresh.fetch(good)) {
        assertThat(firstPayloadByte(page)).isEqualTo(2);
      }
      assertThat(fresh.pinnedCount()).isZero();
    }
  }

  @Test
  void invalidPageIdFailsWithoutDisturbingThePool() {
    BufferPool pool = new BufferPool(pager, 1);
    int id = newPage(pool, 3);

    assertThatThrownBy(() -> pool.fetch(id + 10)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> pool.fetch(0)).isInstanceOf(IllegalArgumentException.class);

    try (PinnedPage page = pool.fetch(id)) {
      assertThat(firstPayloadByte(page)).isEqualTo(3);
    }
  }

  @Test
  void poolNeedsAtLeastOneFrame() {
    assertThatThrownBy(() -> new BufferPool(pager, 0)).isInstanceOf(IllegalArgumentException.class);
    assertThat(new BufferPool(pager, 3).frameCount()).isEqualTo(3);
  }
}
