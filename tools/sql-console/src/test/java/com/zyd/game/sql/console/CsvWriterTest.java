package com.zyd.game.sql.console;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@link CsvWriter} 的转义与 BOM。 */
public class CsvWriterTest {

    @Test
    public void headerStartsWithBom() {
        String header = CsvWriter.header(List.of("a", "b"));
        assertTrue(header.startsWith("\uFEFF"));
        assertTrue(header.endsWith("\r\n"));
        assertTrue(header.contains("a,b"));
    }

    @Test
    public void lineUsesCrlf() {
        assertEquals("1,2\r\n", CsvWriter.line(List.of("1", "2")));
    }

    @Test
    public void quotesCommaQuoteAndNewline() {
        assertTrue(CsvWriter.line(List.of("a,b")).contains("\"a,b\""));
        assertTrue(CsvWriter.line(List.of("a\"b")).contains("\"a\"\"b\""));
        assertTrue(CsvWriter.line(List.of("a\nb")).contains("\"a\nb\""));
    }

    @Test
    public void nullCellIsEmpty() {
        assertEquals("", CsvWriter.cell(null));
        assertEquals("\r\n", CsvWriter.line(java.util.Arrays.asList((String) null)));
    }

    @Test
    public void plainTextIsNotQuoted() {
        assertEquals("abc", CsvWriter.cell("abc"));
    }

    @Test
    public void leadingOrTrailingSpaceIsQuoted() {
        assertEquals("\" abc\"", CsvWriter.cell(" abc"));
        assertEquals("\"abc \"", CsvWriter.cell("abc "));
    }
}
