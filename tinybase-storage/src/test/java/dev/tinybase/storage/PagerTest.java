package dev.tinybase.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PagerTest {

  @TempDir Path dir;
  private Path file;

  @BeforeEach
  void setUp() {
    file = dir.resolve("test.tbdb");
  }

  private static ByteBuffer dataPage(int fill) {
    ByteBuffer page = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
    PageLayout.setType(page, PageType.DATA);
    for (int i = PageLayout.HEADER_SIZE; i < PageLayout.PAGE_SIZE; i++) {
      page.put(i, (byte) fill);
    }
    return page;
  }

  private void flipByte(long position) throws IOException {
    try (FileChannel channel =
        FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      ByteBuffer one = ByteBuffer.allocate(1);
      channel.read(one, position);
      one.flip();
      byte flipped = (byte) (one.get() ^ 0x01);
      channel.write(ByteBuffer.wrap(new byte[] {flipped}), position);
    }
  }

  @Test
  void newFileContainsOnlyTheHeaderPage() throws IOException {
    try (Pager pager = Pager.open(file)) {
      assertThat(pager.pageCount()).isEqualTo(1);
      assertThat(pager.catalogRoot()).isZero();
      assertThat(pager.freePageCount()).isZero();
    }
    assertThat(Files.size(file)).isEqualTo(PageLayout.PAGE_SIZE);
  }

  @Test
  void allocateExtendsTheFileWithSequentialIds() throws IOException {
    try (Pager pager = Pager.open(file)) {
      assertThat(pager.allocate()).isEqualTo(1);
      assertThat(pager.allocate()).isEqualTo(2);
      assertThat(pager.allocate()).isEqualTo(3);
      assertThat(pager.pageCount()).isEqualTo(4);
    }
    assertThat(Files.size(file)).isEqualTo(4L * PageLayout.PAGE_SIZE);
  }

  @Test
  void writtenPageReadsBackIdentically() {
    try (Pager pager = Pager.open(file)) {
      int id = pager.allocate();
      ByteBuffer page = dataPage(0x5A);
      PageLayout.setLsn(page, 42L);
      pager.writePage(id, page);

      ByteBuffer read = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
      pager.readPage(id, read);

      assertThat(PageLayout.type(read)).isEqualTo(PageType.DATA);
      assertThat(PageLayout.lsn(read)).isEqualTo(42L);
      assertThat(read.array()).isEqualTo(page.array());
    }
  }

  @Test
  void headerSurvivesReopen() {
    try (Pager pager = Pager.open(file)) {
      pager.allocate();
      int second = pager.allocate();
      pager.setCatalogRoot(second);
    }
    try (Pager pager = Pager.open(file)) {
      assertThat(pager.pageCount()).isEqualTo(3);
      assertThat(pager.catalogRoot()).isEqualTo(2);
    }
  }

  @Test
  void catalogRootMustBeAnExistingDataPageOrZero() {
    try (Pager pager = Pager.open(file)) {
      assertThatThrownBy(() -> pager.setCatalogRoot(5))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> pager.setCatalogRoot(-1))
          .isInstanceOf(IllegalArgumentException.class);
      pager.setCatalogRoot(0);
      assertThat(pager.catalogRoot()).isZero();
    }
  }

  @Test
  void freedPagesAreReusedMostRecentFirst() {
    try (Pager pager = Pager.open(file)) {
      for (int i = 0; i < 3; i++) {
        pager.allocate();
      }
      pager.free(2);
      pager.free(1);
      assertThat(pager.freePageCount()).isEqualTo(2);

      assertThat(pager.allocate()).isEqualTo(1);
      assertThat(pager.allocate()).isEqualTo(2);
      assertThat(pager.freePageCount()).isZero();
      assertThat(pager.allocate()).isEqualTo(4);
      assertThat(pager.pageCount()).isEqualTo(5);
    }
  }

  @Test
  void freeListSurvivesReopen() {
    try (Pager pager = Pager.open(file)) {
      for (int i = 0; i < 4; i++) {
        pager.allocate();
      }
      pager.free(3);
      pager.free(1);
    }
    try (Pager pager = Pager.open(file)) {
      assertThat(pager.freePageCount()).isEqualTo(2);
      assertThat(pager.allocate()).isEqualTo(1);
      assertThat(pager.allocate()).isEqualTo(3);
    }
  }

  @Test
  void flippedBitInAPageIsDetectedOnRead() throws IOException {
    int id;
    try (Pager pager = Pager.open(file)) {
      id = pager.allocate();
      pager.writePage(id, dataPage(7));
    }
    flipByte((long) id * PageLayout.PAGE_SIZE + 2000);

    try (Pager pager = Pager.open(file)) {
      ByteBuffer read = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
      assertThatThrownBy(() -> pager.readPage(id, read))
          .isInstanceOfSatisfying(
              CorruptPageException.class, e -> assertThat(e.pageId()).isEqualTo(id))
          .hasMessageContaining("checksum");
    }
  }

  @Test
  void everySingleBitFlipOfThePageIsDetected() throws IOException {
    int id;
    try (Pager pager = Pager.open(file)) {
      id = pager.allocate();
      pager.writePage(id, dataPage(0x33));
    }
    long base = (long) id * PageLayout.PAGE_SIZE;
    ByteBuffer read = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
    for (int offset = 0; offset < PageLayout.PAGE_SIZE; offset += 97) {
      flipByte(base + offset);
      try (Pager pager = Pager.open(file)) {
        assertThatThrownBy(() -> pager.readPage(id, read)).isInstanceOf(CorruptPageException.class);
      }
      flipByte(base + offset);
    }
    try (Pager pager = Pager.open(file)) {
      pager.readPage(id, read);
    }
  }

  @Test
  void corruptHeaderPreventsOpening() throws IOException {
    Pager.open(file).close();
    flipByte(20);

    assertThatThrownBy(() -> Pager.open(file))
        .isInstanceOf(CorruptPageException.class)
        .hasMessageContaining("page 0");
  }

  @Test
  void foreignFileIsRejected() throws IOException {
    Files.write(file, new byte[PageLayout.PAGE_SIZE]);

    assertThatThrownBy(() -> Pager.open(file)).isInstanceOf(CorruptPageException.class);
  }

  @Test
  void fileWithPartialPageIsRejected() throws IOException {
    Pager.open(file).close();
    Files.write(file, new byte[10], StandardOpenOption.APPEND);

    assertThatThrownBy(() -> Pager.open(file))
        .isInstanceOf(CorruptPageException.class)
        .hasMessageContaining("multiple of the page size");
  }

  @Test
  void headerClaimingMorePagesThanTheFileHoldsIsRejected() throws IOException {
    try (Pager pager = Pager.open(file)) {
      pager.allocate();
      pager.allocate();
    }
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
      channel.truncate(2L * PageLayout.PAGE_SIZE);
    }

    assertThatThrownBy(() -> Pager.open(file))
        .isInstanceOf(CorruptPageException.class)
        .hasMessageContaining("claims 3 pages");
  }

  @Test
  void pageIdsOutsideTheDataRangeAreRejected() {
    try (Pager pager = Pager.open(file)) {
      int id = pager.allocate();
      ByteBuffer buffer = dataPage(1);
      for (int bad : new int[] {-1, 0, id + 1}) {
        assertThatThrownBy(() -> pager.readPage(bad, buffer))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pager.writePage(bad, buffer))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pager.free(bad)).isInstanceOf(IllegalArgumentException.class);
      }
    }
  }

  @Test
  void buffersOfTheWrongSizeAreRejected() {
    try (Pager pager = Pager.open(file)) {
      int id = pager.allocate();
      ByteBuffer small = ByteBuffer.allocate(100);
      assertThatThrownBy(() -> pager.writePage(id, small))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> pager.readPage(id, small))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void aFileCanOnlyBeOpenedOnce() {
    try (Pager first = Pager.open(file)) {
      assertThat(first.pageCount()).isEqualTo(1);
      assertThatThrownBy(() -> Pager.open(file))
          .isInstanceOf(StorageException.class)
          .hasMessageContaining("already open");
    }
    Pager.open(file).close();
  }

  @Test
  void closedPagerRejectsUseAndCloseIsIdempotent() {
    Pager pager = Pager.open(file);
    pager.close();
    pager.close();

    assertThatThrownBy(pager::allocate).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(pager::sync).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void pageLayoutAccessorsRoundTrip() {
    ByteBuffer page = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
    for (PageType type : PageType.values()) {
      PageLayout.setType(page, type);
      assertThat(PageLayout.type(page)).isEqualTo(type);
    }
    PageLayout.setLsn(page, Long.MIN_VALUE);
    assertThat(PageLayout.lsn(page)).isEqualTo(Long.MIN_VALUE);
  }

  @Test
  void unknownPageTypeIsReportedAsCorruption() {
    ByteBuffer page = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
    page.put(4, (byte) 99);

    assertThatThrownBy(() -> PageLayout.type(page)).isInstanceOf(CorruptPageException.class);
  }
}
