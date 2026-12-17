package dev.tinybase.cli;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SqlSplitterTest {

  @Test
  void splitsAtSemicolonsAndKeepsTheUnfinishedRest() {
    SqlSplitter.Split split = SqlSplitter.split("SELECT 1; SELECT 2;\nSELECT 3");
    assertThat(split.statements()).containsExactly("SELECT 1", "SELECT 2");
    assertThat(split.rest()).isEqualTo("\nSELECT 3");
  }

  @Test
  void ignoresSemicolonsInStringsNamesAndComments() {
    assertThat(SqlSplitter.split("SELECT ';', \";\" -- ;\n, /* ; */ 1;").statements()).hasSize(1);
    assertThat(SqlSplitter.split("SELECT 'it''s; ok';").statements())
        .containsExactly("SELECT 'it''s; ok'");
  }

  @Test
  void blankAndCommentOnlyTextLeavesNothingPending() {
    assertThat(SqlSplitter.split(" ;; \n").statements()).isEmpty();
    assertThat(SqlSplitter.split(" \n").rest()).isEmpty();
    assertThat(SqlSplitter.split("-- just a note\n").rest()).isEmpty();
    assertThat(SqlSplitter.split("/* note */").rest()).isEmpty();
  }

  @Test
  void unterminatedStringOrCommentIsPending() {
    assertThat(SqlSplitter.split("SELECT 'abc;\n").rest()).isEqualTo("SELECT 'abc;\n");
    assertThat(SqlSplitter.split("/* open ;").rest()).isEqualTo("/* open ;");
    assertThat(SqlSplitter.split("SELECT \"a;").statements()).isEmpty();
  }
}
