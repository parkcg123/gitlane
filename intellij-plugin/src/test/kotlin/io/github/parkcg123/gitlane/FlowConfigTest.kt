package io.github.parkcg123.gitlane

import io.github.parkcg123.gitlane.config.FlowConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class FlowConfigTest {
    @Test
    fun `returns defaults when config file does not exist`(@TempDir tempDir: Path) {
        val loaded = FlowConfig.loadWithWarning(tempDir)
        assertNull(loaded.warning)
        assertEquals(FlowConfig(), loaded.config)
    }

    @Test
    fun `parses valid repository config file`(@TempDir tempDir: Path) {
        Files.writeString(
            tempDir.resolve(FlowConfig.CONFIG_FILENAME),
            """
            {
              "useDevelopBranch": false,
              "developBranch": "stage",
              "masterBranch": "main",
              "remote": "upstream",
              "dateFormat": "YYYYMMDD",
              "separator": "-",
              "returnToDevelopAfterRelease": false,
              "useNoFastForwardMerge": false
            }
            """.trimIndent(),
        )

        val loaded = FlowConfig.loadWithWarning(tempDir)
        assertNull(loaded.warning)
        assertFalse(loaded.config.useDevelopBranch)
        assertEquals("stage", loaded.config.developBranch)
        assertEquals("main", loaded.config.masterBranch)
        assertEquals("upstream", loaded.config.remote)
        assertEquals("-", loaded.config.separator)
        assertFalse(loaded.config.returnToDevelopAfterRelease)
        assertFalse(loaded.config.useNoFastForwardMerge)
    }

    @Test
    fun `falls back to defaults with warning on malformed or non-object json`(@TempDir tempDir: Path) {
        Files.writeString(tempDir.resolve(FlowConfig.CONFIG_FILENAME), "{ broken json")
        val malformed = FlowConfig.loadWithWarning(tempDir)
        assertNotNull(malformed.warning)
        assertEquals(FlowConfig(), malformed.config)

        Files.writeString(tempDir.resolve(FlowConfig.CONFIG_FILENAME), "[1, 2, 3]")
        val nonObject = FlowConfig.loadWithWarning(tempDir)
        assertNotNull(nonObject.warning)
        assertEquals(FlowConfig(), nonObject.config)
    }

    @Test
    fun `writes to dot git gitlane json and prioritizes it over legacy root config`(@TempDir tempDir: Path) {
        val dotGit = tempDir.resolve(".git")
        Files.createDirectories(dotGit)

        Files.writeString(
            tempDir.resolve(FlowConfig.CONFIG_FILENAME),
            """{"useDevelopBranch": true, "masterBranch": "legacy-master", "remote": "legacy"}""",
        )

        val written = FlowConfig.writeToRepo(
            tempDir,
            FlowConfig(useDevelopBranch = false, masterBranch = "main", remote = "origin"),
        )
        assertEquals(dotGit.resolve(FlowConfig.LOCAL_CONFIG_FILENAME), written)
        assertTrue(Files.isRegularFile(written))

        val loaded = FlowConfig.loadWithWarning(tempDir)
        assertNull(loaded.warning)
        assertFalse(loaded.config.useDevelopBranch)
        assertEquals("main", loaded.config.masterBranch)
        assertEquals("origin", loaded.config.remote)
    }

    @Test
    fun `resolves worktree gitdir and commondir for config path`(@TempDir tempDir: Path) {
        val mainRepo = tempDir.resolve("main-repo")
        val commonGitDir = mainRepo.resolve(".git")
        val worktreeGitDir = commonGitDir.resolve("worktrees/wt1")
        Files.createDirectories(worktreeGitDir)

        val worktreeRoot = tempDir.resolve("wt1")
        Files.createDirectories(worktreeRoot)
        Files.writeString(worktreeRoot.resolve(".git"), "gitdir: $worktreeGitDir\n")
        Files.writeString(worktreeGitDir.resolve("commondir"), "../..\n")

        val written = FlowConfig.writeToRepo(
            worktreeRoot,
            FlowConfig(useDevelopBranch = false, masterBranch = "main"),
        )
        assertEquals(commonGitDir.normalize().resolve(FlowConfig.LOCAL_CONFIG_FILENAME), written)

        val loaded = FlowConfig.loadWithWarning(worktreeRoot)
        assertNull(loaded.warning)
        assertFalse(loaded.config.useDevelopBranch)
        assertEquals("main", loaded.config.masterBranch)
    }

    @Test
    fun `loads config files saved with a UTF-8 BOM`(@TempDir tempDir: Path) {
        Files.writeString(
            tempDir.resolve(FlowConfig.CONFIG_FILENAME),
            "﻿{\"developBranch\": \"stage\", \"separator\": \"-\"}",
        )
        val loaded = FlowConfig.loadWithWarning(tempDir)
        assertNull(loaded.warning)
        assertEquals("stage", loaded.config.developBranch)
        assertEquals("-", loaded.config.separator)
    }

    @Test
    fun `rejects separators that are unsafe inside a git ref and falls back with a warning`(@TempDir tempDir: Path) {
        listOf("_", "-", "__", ".").forEach { assertTrue(FlowConfig.isValidSeparator(it), "'$it' should be valid") }
        listOf("/", " ", "a b", "___", "~", "^", ":", "?", "*", "[", "\\", "..", "\t").forEach {
            assertFalse(FlowConfig.isValidSeparator(it), "'$it' should be rejected")
        }

        Files.writeString(
            tempDir.resolve(FlowConfig.CONFIG_FILENAME),
            "{\"separator\": \"/\", \"developBranch\": \"stage\"}",
        )
        val loaded = FlowConfig.loadWithWarning(tempDir)
        assertEquals("_", loaded.config.separator)
        assertEquals("stage", loaded.config.developBranch)
        assertTrue(loaded.warning.orEmpty().contains("separator 값('/')"))
    }
}
