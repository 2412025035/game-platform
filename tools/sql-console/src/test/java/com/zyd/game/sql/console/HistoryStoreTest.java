package com.zyd.game.sql.console;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@link HistoryStore} 的顺序、上限与损坏处置。 */
public class HistoryStoreTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path file;

    @Before
    public void setUp() {
        file = folder.getRoot().toPath().resolve("history.json");
    }

    private static HistoryEntry entry(String sql) {
        HistoryEntry entry = new HistoryEntry();
        entry.setAt(System.currentTimeMillis());
        entry.setProfileName("p");
        entry.setDatabase("db");
        entry.setSql(sql);
        entry.setElapsedMs(1);
        entry.setOk(true);
        entry.setSummary("1 条语句");
        entry.setError("");
        return entry;
    }

    @Test
    public void newestFirstAndPersists() {
        HistoryStore store = new HistoryStore(file);
        store.add(entry("select 1"));
        store.add(entry("select 2"));

        List<HistoryEntry> list = store.list();
        assertEquals(2, list.size());
        assertEquals("select 2", list.get(0).getSql());

        HistoryStore reloaded = new HistoryStore(file);
        assertEquals("select 2", reloaded.list().get(0).getSql());
    }

    @Test
    public void capsEntries() {
        HistoryStore store = new HistoryStore(file);
        for (int i = 0; i < HistoryStore.MAX_ENTRIES + 5; i++) {
            store.add(entry("select " + i));
        }
        List<HistoryEntry> list = store.list();
        assertEquals(HistoryStore.MAX_ENTRIES, list.size());
        assertEquals("select " + (HistoryStore.MAX_ENTRIES + 4), list.get(0).getSql());
    }

    @Test
    public void longSqlIsTruncatedInHistory() {
        HistoryStore store = new HistoryStore(file);
        String longSql = "x".repeat(HistoryEntry.MAX_SQL_CHARS + 100);
        store.add(entry(longSql));
        String stored = store.list().get(0).getSql();
        assertTrue(stored.length() < longSql.length());
        assertTrue(stored.contains("只保留前"));
    }

    @Test
    public void corruptFileIsRenamedAndHistoryStartsEmpty() throws Exception {
        Files.writeString(file, "not a json array", StandardCharsets.UTF_8);
        HistoryStore store = new HistoryStore(file);
        assertTrue(store.list().isEmpty());
        try (Stream<Path> files = Files.list(file.getParent())) {
            assertTrue(files.anyMatch(path -> path.getFileName().toString().startsWith("history.json.corrupt-")));
        }
    }

    @Test
    public void clearEmptiesFile() {
        HistoryStore store = new HistoryStore(file);
        store.add(entry("select 1"));
        store.clear();
        assertTrue(store.list().isEmpty());
        assertTrue(new HistoryStore(file).list().isEmpty());
    }
}
