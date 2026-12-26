package com.zyd.game.gm.asset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

/**
 * 发布目录的边界：矩阵读得到、提升是复制、冲突要 force、路径不能穿越、匿名不能写。
 */
class AssetReleaseStoreTest {

    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC);

    @TempDir
    Path root;

    private AssetReleaseStore store() {
        return new AssetReleaseStore(root, "default", CLOCK);
    }

    private void writeManifest(String appId, String group, String buildId) throws IOException {
        Path path = root.resolve("apps").resolve(appId).resolve("g").resolve(group).resolve("manifest.json");
        Files.createDirectories(path.getParent());
        Files.writeString(path, "{\"schema\":2,\"appId\":\"" + appId + "\",\"buildId\":\"" + buildId
                + "\",\"group\":\"" + group + "\",\"files\":[{\"path\":\"a.js\",\"integrity\":\"sha256-AA==\",\"size\":3}]}",
                StandardCharsets.UTF_8);
    }

    @Test
    void matrixListsEveryGroup() throws IOException {
        writeManifest("doudizhu", "default", "b-1");
        writeManifest("doudizhu", "canary-a", "b-2");
        Map<String, Map<String, AssetReleaseStore.GroupEntry>> matrix = store().matrix();
        assertEquals("b-1", matrix.get("doudizhu").get("default").buildId());
        assertEquals("b-2", matrix.get("doudizhu").get("canary-a").buildId());
        assertEquals(1, matrix.get("doudizhu").get("canary-a").fileCount());
    }

    @Test
    void promoteCopiesBytesAndRecordsJournal() throws IOException {
        writeManifest("doudizhu", "canary-a", "b-2");
        AssetReleaseStore.ReleaseResult result = store().promote("alice", "doudizhu", "canary-a", "default", false, "放量");
        assertTrue(result.ok());
        assertEquals("b-2", store().matrix().get("doudizhu").get("default").buildId());
        List<AssetReleaseStore.JournalEntry> journal = store().recentJournal(10);
        assertEquals(1, journal.size());
        assertEquals("alice", journal.get(0).operator());
        assertEquals("b-2", journal.get(0).buildId());
    }

    @Test
    void promoteRewritesTargetGroupButKeepsFilesAndIntegrity() throws IOException {
        writeManifest("doudizhu", "canary-a", "b-2");
        Path source = root.resolve("apps/doudizhu/g/canary-a/manifest.json");
        JsonObject sourceJson = JsonParser.parseString(Files.readString(source, StandardCharsets.UTF_8)).getAsJsonObject();
        String sourceFiles = sourceJson.getAsJsonArray("files").toString();

        AssetReleaseStore.ReleaseResult result = store().promote("alice", "doudizhu", "canary-a", "default", false, "放量");
        assertTrue(result.ok());
        Path target = root.resolve("apps/doudizhu/g/default/manifest.json");
        JsonObject targetJson = JsonParser.parseString(Files.readString(target, StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("default", targetJson.get("group").getAsString());
        assertEquals("b-2", targetJson.get("buildId").getAsString());
        assertEquals(sourceFiles, targetJson.getAsJsonArray("files").toString());
        // 源组清单不被改写
        JsonObject stillSource = JsonParser.parseString(Files.readString(source, StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("canary-a", stillSource.get("group").getAsString());
    }

    @Test
    void shellPromoteIsRejected() throws IOException {
        Files.writeString(root.resolve("manifest.json"),
                "{\"schema\":2,\"shellBuildId\":\"b-shell-1\",\"apps\":[\"doudizhu\"],"
                        + "\"files\":[{\"path\":\"index.html\",\"integrity\":\"sha256-AA==\"}]}",
                StandardCharsets.UTF_8);
        AssetReleaseStore.ReleaseResult result = store().promote("alice", "shell", "default", "canary-a", false, "");
        assertFalse(result.ok());
        assertEquals(AssetReleaseReason.BAD_INPUT, result.reason());
    }

    @Test
    void conflictRequiresForce() throws IOException {
        writeManifest("doudizhu", "canary-a", "b-2");
        writeManifest("doudizhu", "default", "b-1");
        AssetReleaseStore store = store();
        AssetReleaseStore.ReleaseResult rejected = store.promote("alice", "doudizhu", "canary-a", "default", false, "");
        assertFalse(rejected.ok());
        assertEquals(AssetReleaseReason.CONFLICT, rejected.reason());
        AssetReleaseStore.ReleaseResult forced = store.promote("alice", "doudizhu", "canary-a", "default", true, "覆盖");
        assertTrue(forced.ok());
        assertEquals("b-2", store.matrix().get("doudizhu").get("default").buildId());
    }

    @Test
    void identicalTargetIsUnchanged() throws IOException {
        writeManifest("doudizhu", "canary-a", "b-2");
        writeManifest("doudizhu", "default", "b-2");
        AssetReleaseStore.ReleaseResult result = store().promote("alice", "doudizhu", "canary-a", "default", false, "");
        assertFalse(result.ok());
        assertEquals(AssetReleaseReason.UNCHANGED, result.reason());
    }

    @Test
    void missingSourceIsRejected() throws IOException {
        AssetReleaseStore.ReleaseResult result = store().promote("alice", "doudizhu", "nope", "default", false, "");
        assertEquals(AssetReleaseReason.SOURCE_EMPTY, result.reason());
    }

    @Test
    void pathTraversalIsRejected() throws IOException {
        writeManifest("doudizhu", "default", "b-1");
        assertEquals(AssetReleaseReason.BAD_INPUT,
                store().promote("alice", "../evil", "default", "x", false, "").reason());
        assertEquals(AssetReleaseReason.BAD_INPUT,
                store().promote("alice", "doudizhu", "default", "../x", false, "").reason());
    }

    @Test
    void controllerTakesOperatorFromSession() throws IOException {
        writeManifest("doudizhu", "canary-a", "b-2");
        AssetReleaseController controller = new AssetReleaseController(store());
        UsernamePasswordAuthenticationToken alice = new UsernamePasswordAuthenticationToken("alice", "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM_OPERATOR"));
        AssetReleaseStore.ReleaseResult result = controller.promote(
                new AssetReleaseController.PromoteRequest("doudizhu", "canary-a", "default", false, ""), alice);
        assertEquals("alice", result.entry().operator());
    }

    @Test
    void anonymousCannotPromote() {
        AssetReleaseController controller = new AssetReleaseController(store());
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> controller.promote(
                new AssetReleaseController.PromoteRequest("doudizhu", "a", "default", false, ""), anonymous));
        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
    }
}
