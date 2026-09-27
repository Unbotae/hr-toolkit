package com.hrtoolkit.console.features.database.terminal;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SqlScriptSplitterTest {
    @Test
    void splitsOrdinaryStatementsWithoutBreakingStringsOrComments() {
        String sql = "select ';' as value; -- keep ; here\n"
                + "update A01 set NAME='a'';b' where ID=1; /* ; */ delete from A02;";

        assertThat(SqlScriptSplitter.split(sql)).containsExactly(
                "select ';' as value",
                "-- keep ; here\nupdate A01 set NAME='a'';b' where ID=1",
                "/* ; */ delete from A02");
    }

    @Test
    void keepsStoredProgramTogetherWhenSlashIsTheDelimiter() {
        String sql = "create or replace procedure P_TEST as\nbegin\n  update A01 set A='x';\nend;\n/\nselect 1;";

        assertThat(SqlScriptSplitter.split(sql)).containsExactly(
                "create or replace procedure P_TEST as\nbegin\n  update A01 set A='x';\nend;",
                "select 1");
    }

    @Test
    void honorsMysqlDelimiterDirectivesWithoutSendingThemToJdbc() {
        String sql = "DELIMITER $$\nCREATE PROCEDURE P_TEST()\nBEGIN\n  SELECT 1;\nEND$$\nDELIMITER ;\nSELECT 2;";

        assertThat(SqlScriptSplitter.split(sql)).containsExactly(
                "CREATE PROCEDURE P_TEST()\nBEGIN\n  SELECT 1;\nEND",
                "SELECT 2");
    }
}
