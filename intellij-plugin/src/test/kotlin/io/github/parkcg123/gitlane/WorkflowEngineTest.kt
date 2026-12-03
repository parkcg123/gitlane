package io.github.parkcg123.gitlane

import io.github.parkcg123.gitlane.config.FlowConfig
import io.github.parkcg123.gitlane.git.GitRunner
import io.github.parkcg123.gitlane.git.GitRunnerException
import io.github.parkcg123.gitlane.workflow.BranchCleanupCandidate
import io.github.parkcg123.gitlane.workflow.ConflictPromptChoice
import io.github.parkcg123.gitlane.workflow.MergeTargetChoice
import io.github.parkcg123.gitlane.workflow.MergeToDevelopChoice
import io.github.parkcg123.gitlane.workflow.PendingConflictContext
import io.github.parkcg123.gitlane.workflow.StartBaseChoice
import io.github.parkcg123.gitlane.workflow.WorkflowEngine
import io.github.parkcg123.gitlane.workflow.WorkflowStatus
import io.github.parkcg123.gitlane.workflow.WorkflowUi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

class WorkflowEngineTest {
    private class ScriptedUi(
        var startBaseChoice: StartBaseChoice = StartBaseChoice.DEVELOP,
        var taskName: String? = "login_fix",
        var dirtyStart: Boolean = false,
        var stashMessage: String? = null,
        var popStash: Boolean = false,
        var existingBranch: Boolean = false,
        var mergeTargetChoice: MergeTargetChoice = MergeTargetChoice.DEVELOP,
        var mergeChoice: MergeToDevelopChoice = MergeToDevelopChoice.DELETE,
        var deleteAlreadyMerged: Boolean = false,
        var deleteTaskConfirm: Boolean = true,
        var selectedBranchesToDelete: ((List<String>) -> List<String>?) = { it },
        var releaseConfirm: Boolean = true,
        var abortConfirm: Boolean = true,
        var conflictAction: ConflictPromptChoice = ConflictPromptChoice.LATER,
    ) : WorkflowUi {
        private var pending: PendingConflictContext? = null
        val infoMessages = mutableListOf<String>()
        val warningMessages = mutableListOf<String>()
        val errorMessages = mutableListOf<String>()
        val openedConflictFiles = mutableListOf<List<String>>()
        var startBasePromptCount: Int = 0
        var lastDirtyFiles: List<String> = emptyList()

        override fun promptStartBaseBranch(developBranch: String, masterBranch: String): StartBaseChoice {
            startBasePromptCount += 1
            return startBaseChoice
        }

        override fun promptTaskName(datePrefix: String): String? = taskName
        override fun promptDirtyStartStashMessage(changedFiles: List<String>, defaultMessage: String): String? {
            lastDirtyFiles = changedFiles
            if (!dirtyStart) {
                return null
            }
            return stashMessage ?: defaultMessage
        }
        override fun confirmPopStash(taskBranch: String): Boolean = popStash
        override fun confirmExistingBranch(branchName: String): Boolean = existingBranch
        override fun promptMergeTarget(
            taskBranch: String,
            developBranch: String,
            masterBranch: String,
        ): MergeTargetChoice = mergeTargetChoice

        override fun confirmMergeToDevelop(
            taskBranch: String,
            developBranch: String,
            commitCount: Int,
            aheadCommits: List<String>,
        ): MergeToDevelopChoice = mergeChoice

        override fun confirmDeleteAlreadyMergedBranch(
            taskBranch: String,
            targetSummary: String,
        ): Boolean = deleteAlreadyMerged

        override fun confirmDeleteTaskBranch(
            taskBranch: String,
            unmergedCommitCount: Int,
            returnBranch: String,
        ): Boolean = deleteTaskConfirm

        var lastCleanupCandidates: List<BranchCleanupCandidate> = emptyList()

        override fun promptSelectBranchesToDelete(candidates: List<BranchCleanupCandidate>): List<String>? {
            lastCleanupCandidates = candidates
            return selectedBranchesToDelete(candidates.map { it.branch })
        }

        override fun confirmReleaseToMaster(
            developBranch: String,
            masterBranch: String,
            aheadCommits: List<String>,
        ): Boolean = releaseConfirm

        override fun confirmAbortMerge(targetBranch: String): Boolean = abortConfirm

        override fun promptConflictAction(
            context: PendingConflictContext,
            conflictedFiles: List<String>,
        ): ConflictPromptChoice = conflictAction

        override fun showInfo(message: String) {
            infoMessages.add(message)
        }

        override fun showWarning(message: String) {
            warningMessages.add(message)
        }

        override fun showError(message: String) {
            errorMessages.add(message)
        }

        override fun openConflictedFiles(files: List<String>) {
            openedConflictFiles.add(files)
        }

        override fun getPendingConflict(): PendingConflictContext? = pending

        override fun setPendingConflict(context: PendingConflictContext?) {
            pending = context
        }
    }

    private data class RepoFixture(
        val origin: Path,
        val work: Path,
        val peer: Path,
    )

    private fun runGit(cwd: Path, vararg args: String): String {
        val process = ProcessBuilder("git", *args)
            .directory(cwd.toFile())
            .apply { environment()["GIT_TERMINAL_PROMPT"] = "0" }
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val exitCode = process.waitFor()
        require(exitCode == 0) { "git ${args.joinToString(" ")} failed ($exitCode): $output" }
        return output.trim()
    }

    private fun createFixture(root: Path): RepoFixture {
        val origin = root.resolve("origin.git")
        val seed = root.resolve("seed")
        val work = root.resolve("work")
        val peer = root.resolve("peer")

        Files.createDirectories(origin)
        runGit(origin, "init", "--bare")

        runGit(root, "clone", origin.toString(), seed.toString())
        runGit(seed, "config", "user.email", "test@example.com")
        runGit(seed, "config", "user.name", "Test User")
        Files.writeString(seed.resolve("app.txt"), "initial\n")
        runGit(seed, "add", "app.txt")
        runGit(seed, "commit", "-m", "initial commit")
        runGit(seed, "checkout", "-B", "master")
        runGit(seed, "push", "-u", "origin", "master")
        runGit(seed, "checkout", "-b", "develop")
        runGit(seed, "push", "-u", "origin", "develop")

        runGit(root, "clone", "-b", "develop", origin.toString(), work.toString())
        runGit(work, "config", "user.email", "dev@example.com")
        runGit(work, "config", "user.name", "Dev User")

        runGit(root, "clone", "-b", "develop", origin.toString(), peer.toString())
        runGit(peer, "config", "user.email", "peer@example.com")
        runGit(peer, "config", "user.name", "Peer User")

        return RepoFixture(origin, work, peer)
    }

    private val fixedDate: LocalDate = LocalDate.of(2026, 11, 19)

    @Test
    fun `startTask syncs develop, creates branch, and handles dirty stash`(@TempDir root: Path) {
        val fixture = createFixture(root)
        Files.writeString(fixture.peer.resolve("peer.txt"), "from peer\n")
        runGit(fixture.peer, "add", "peer.txt")
        runGit(fixture.peer, "commit", "-m", "peer update")
        runGit(fixture.peer, "push", "origin", "develop")

        Files.writeString(fixture.work.resolve("app.txt"), "dirty local edit\n")

        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "  oauth   login ", dirtyStart = true)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        val result = engine.startTask()
        assertEquals(WorkflowStatus.SUCCESS, result.status)
        assertEquals("20261119_oauth_login", result.branch)
        assertEquals("20261119_oauth_login", git.getCurrentBranch())
        assertTrue(Files.exists(fixture.work.resolve("peer.txt")))
        assertEquals("initial\n", Files.readString(fixture.work.resolve("app.txt")))
        assertTrue(runGit(fixture.work, "stash", "list").contains("gitlane: auto-stash (develop, 20261119)"))
    }

    @Test
    fun `mergeToDevelop supports delete and keep modes and blocks protected or dirty states`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "feature_a", mergeChoice = MergeToDevelopChoice.DELETE)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        // Protected branch guardrail
        val blockedProtected = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.BLOCKED, blockedProtected.status)

        // Create task branch and commit
        engine.startTask()
        Files.writeString(fixture.work.resolve("feature.txt"), "feature a\n")
        runGit(fixture.work, "add", "feature.txt")
        runGit(fixture.work, "commit", "-m", "feat: add feature a")

        // Dirty tree guardrail
        Files.writeString(fixture.work.resolve("uncommitted.txt"), "wip\n")
        val blockedDirty = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.BLOCKED, blockedDirty.status)
        Files.delete(fixture.work.resolve("uncommitted.txt"))

        // Delete mode
        val mergedDelete = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, mergedDelete.status)
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_feature_a"))
        assertTrue(runGit(fixture.work, "log", "-1", "--pretty=%P", "origin/develop").contains(" "))

        // Keep mode
        ui.taskName = "feature_b"
        ui.mergeChoice = MergeToDevelopChoice.KEEP
        engine.startTask()
        Files.writeString(fixture.work.resolve("feature_b.txt"), "feature b\n")
        runGit(fixture.work, "add", "feature_b.txt")
        runGit(fixture.work, "commit", "-m", "feat: add feature b")

        val mergedKeep = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, mergedKeep.status)
        assertEquals("20261119_feature_b", git.getCurrentBranch())
        assertTrue(git.branchExistsLocal("20261119_feature_b"))
    }

    @Test
    fun `releaseToMaster merges develop into master, pushes, and returns to develop`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "release_item")
        val engine = WorkflowEngine(git, ui, FlowConfig(returnToDevelopAfterRelease = true)) { fixedDate }

        engine.startTask()
        Files.writeString(fixture.work.resolve("release.txt"), "release content\n")
        runGit(fixture.work, "add", "release.txt")
        runGit(fixture.work, "commit", "-m", "feat: ready for release")
        engine.mergeToDevelop()

        val releaseResult = engine.releaseToMaster()
        assertEquals(WorkflowStatus.SUCCESS, releaseResult.status)
        assertEquals("develop", git.getCurrentBranch())
        assertEquals(
            runGit(fixture.work, "rev-parse", "master"),
            runGit(fixture.work, "rev-parse", "origin/master"),
        )
        assertTrue(git.getAheadCommits("master", "develop").isEmpty())
    }

    @Test
    fun `conflict flow supports abort and resolve-then-continue`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "conflict_fix", mergeChoice = MergeToDevelopChoice.DELETE)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        Files.writeString(fixture.work.resolve("app.txt"), "from task\n")
        runGit(fixture.work, "add", "app.txt")
        runGit(fixture.work, "commit", "-m", "task change")

        // Peer pushes conflicting change on develop
        Files.writeString(fixture.peer.resolve("app.txt"), "from peer\n")
        runGit(fixture.peer, "add", "app.txt")
        runGit(fixture.peer, "commit", "-m", "peer change")
        runGit(fixture.peer, "push", "origin", "develop")

        // Case 1: Abort immediately from conflict prompt
        ui.conflictAction = ConflictPromptChoice.ABORT
        val aborted = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, aborted.status)
        assertFalse(git.isMergeInProgress())
        assertEquals("20261119_conflict_fix", git.getCurrentBranch())
        assertNull(ui.getPendingConflict())

        // Case 2: Pause on conflict, resolve file, then continueAfterConflict
        ui.conflictAction = ConflictPromptChoice.LATER
        val conflicted = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.CONFLICT, conflicted.status)
        assertTrue(git.isMergeInProgress())
        assertEquals(listOf("app.txt"), git.getConflictedFiles())
        assertEquals("develop", ui.getPendingConflict()?.targetBranch)

        // Blocked while unresolved
        val stillConflicted = engine.continueAfterConflict()
        assertEquals(WorkflowStatus.CONFLICT, stillConflicted.status)
        assertEquals(1, ui.openedConflictFiles.size)

        // Resolve conflict and stage
        Files.writeString(fixture.work.resolve("app.txt"), "resolved content\n")
        runGit(fixture.work, "add", "app.txt")

        val completed = engine.continueAfterConflict()
        assertEquals(WorkflowStatus.SUCCESS, completed.status)
        assertFalse(git.isMergeInProgress())
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_conflict_fix"))
        assertNull(ui.getPendingConflict())
        assertEquals(
            runGit(fixture.work, "rev-parse", "develop"),
            runGit(fixture.work, "rev-parse", "origin/develop"),
        )
    }

    @Test
    fun `direct-to-master mode forks from master, merges directly, and resolves conflicts without develop`(@TempDir root: Path) {
        val origin = root.resolve("origin.git")
        val seed = root.resolve("seed")
        val work = root.resolve("work")
        val peer = root.resolve("peer")

        Files.createDirectories(origin)
        runGit(origin, "init", "--bare")

        runGit(root, "clone", origin.toString(), seed.toString())
        runGit(seed, "config", "user.email", "test@example.com")
        runGit(seed, "config", "user.name", "Test User")
        Files.writeString(seed.resolve("app.txt"), "initial\n")
        runGit(seed, "add", "app.txt")
        runGit(seed, "commit", "-m", "initial commit")
        runGit(seed, "checkout", "-B", "master")
        runGit(seed, "push", "-u", "origin", "master")

        runGit(root, "clone", "-b", "master", origin.toString(), work.toString())
        runGit(work, "config", "user.email", "dev@example.com")
        runGit(work, "config", "user.name", "Dev User")

        runGit(root, "clone", "-b", "master", origin.toString(), peer.toString())
        runGit(peer, "config", "user.email", "peer@example.com")
        runGit(peer, "config", "user.name", "Peer User")

        val git = GitRunner(work)
        val ui = ScriptedUi(taskName = "direct_fix", mergeChoice = MergeToDevelopChoice.DELETE)
        val engine = WorkflowEngine(git, ui, FlowConfig(useDevelopBranch = false)) { fixedDate }

        // releaseToMaster is blocked when develop is disabled
        val blockedRelease = engine.releaseToMaster()
        assertEquals(WorkflowStatus.BLOCKED, blockedRelease.status)

        // Start task directly from master
        val started = engine.startTask()
        assertEquals(WorkflowStatus.SUCCESS, started.status)
        assertEquals("20261119_direct_fix", git.getCurrentBranch())

        // Clean direct merge into master
        Files.writeString(work.resolve("direct.txt"), "direct feature\n")
        runGit(work, "add", "direct.txt")
        runGit(work, "commit", "-m", "feat: direct change")

        val merged = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, merged.status)
        assertEquals("master", merged.branch)
        assertEquals("master", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_direct_fix"))
        assertEquals(
            runGit(work, "rev-parse", "master"),
            runGit(work, "rev-parse", "origin/master"),
        )

        // Direct-to-master conflict + resolve + continue
        ui.taskName = "direct_conflict"
        ui.conflictAction = ConflictPromptChoice.LATER
        engine.startTask()
        Files.writeString(work.resolve("app.txt"), "task direct edit\n")
        runGit(work, "add", "app.txt")
        runGit(work, "commit", "-m", "fix: task direct edit")

        runGit(peer, "pull", "--ff-only", "origin", "master")
        Files.writeString(peer.resolve("app.txt"), "peer master edit\n")
        runGit(peer, "add", "app.txt")
        runGit(peer, "commit", "-m", "fix: peer master edit")
        runGit(peer, "push", "origin", "master")

        val conflicted = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.CONFLICT, conflicted.status)
        assertEquals(PendingConflictContext.KIND_MERGE_TO_MASTER, ui.getPendingConflict()?.kind)
        assertEquals("master", ui.getPendingConflict()?.targetBranch)

        Files.writeString(work.resolve("app.txt"), "resolved direct edit\n")
        runGit(work, "add", "app.txt")

        val completed = engine.continueAfterConflict()
        assertEquals(WorkflowStatus.SUCCESS, completed.status)
        assertEquals("master", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_direct_conflict"))
        assertNull(ui.getPendingConflict())
        assertEquals(
            runGit(work, "rev-parse", "master"),
            runGit(work, "rev-parse", "origin/master"),
        )
    }

    @Test
    fun `hasMergeHeadFile detects normal repo, conflict, abort, subdirectory, worktree, and non-git dir`(@TempDir root: Path) {
        val nonGitDir = root.resolve("not-a-repo")
        Files.createDirectories(nonGitDir)
        assertFalse(GitRunner.hasMergeHeadFile(nonGitDir))

        val fixture = createFixture(root)
        val subDir = fixture.work.resolve("nested/dir")
        Files.createDirectories(subDir)
        assertFalse(GitRunner.hasMergeHeadFile(fixture.work))
        assertFalse(GitRunner.hasMergeHeadFile(subDir))

        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "merge_head_check", conflictAction = ConflictPromptChoice.LATER)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        Files.writeString(fixture.work.resolve("app.txt"), "from task\n")
        runGit(fixture.work, "add", "app.txt")
        runGit(fixture.work, "commit", "-m", "task change")

        Files.writeString(fixture.peer.resolve("app.txt"), "from peer\n")
        runGit(fixture.peer, "add", "app.txt")
        runGit(fixture.peer, "commit", "-m", "peer change")
        runGit(fixture.peer, "push", "origin", "develop")

        val conflicted = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.CONFLICT, conflicted.status)
        assertTrue(GitRunner.hasMergeHeadFile(fixture.work))
        assertTrue(GitRunner.hasMergeHeadFile(subDir))

        git.mergeAbort()
        assertFalse(GitRunner.hasMergeHeadFile(fixture.work))
        assertFalse(GitRunner.hasMergeHeadFile(subDir))

        // Worktree (.git pointer file) conflict & abort detection
        val worktreeDir = root.resolve("wt")
        runGit(fixture.peer, "worktree", "add", "-b", "wt-conflict", worktreeDir.toString(), "HEAD")
        assertTrue(Files.isRegularFile(worktreeDir.resolve(".git")))
        assertFalse(GitRunner.hasMergeHeadFile(worktreeDir))

        Files.writeString(worktreeDir.resolve("app.txt"), "from worktree\n")
        runGit(worktreeDir, "add", "app.txt")
        runGit(worktreeDir, "commit", "-m", "worktree change")

        Files.writeString(fixture.peer.resolve("app.txt"), "from peer second\n")
        runGit(fixture.peer, "add", "app.txt")
        runGit(fixture.peer, "commit", "-m", "peer second change")

        val wtGit = GitRunner(worktreeDir)
        val wtOutcome = wtGit.merge("develop", noFastForward = true)
        assertTrue(wtOutcome.conflicted)
        assertTrue(GitRunner.hasMergeHeadFile(worktreeDir))

        wtGit.mergeAbort()
        assertFalse(GitRunner.hasMergeHeadFile(worktreeDir))
    }

    @Test
    fun `getCurrentBranchFast resolves normal, subdirectory, worktree, detached HEAD, and non-git dir`(@TempDir root: Path) {
        val nonGitDir = root.resolve("not-a-repo")
        Files.createDirectories(nonGitDir)
        assertNull(GitRunner.getCurrentBranchFast(nonGitDir))

        val fixture = createFixture(root)
        val subDir = fixture.work.resolve("nested/dir")
        Files.createDirectories(subDir)
        assertEquals("develop", GitRunner.getCurrentBranchFast(fixture.work))
        assertEquals("develop", GitRunner.getCurrentBranchFast(subDir))

        val worktreeDir = root.resolve("wt-branch")
        runGit(fixture.peer, "worktree", "add", "-b", "wt-topic", worktreeDir.toString(), "HEAD")
        assertEquals("wt-topic", GitRunner.getCurrentBranchFast(worktreeDir))

        val headHash = runGit(fixture.work, "rev-parse", "HEAD")
        runGit(fixture.work, "checkout", "--detach", headHash)
        assertNull(GitRunner.getCurrentBranchFast(fixture.work))
    }

    @Test
    fun `mergeToDevelop supports master-only, both targets with conflict continuation, and already-merged cleanup`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi()
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        // 1) Task -> master directly while develop mode is enabled, delete branch, return to develop
        ui.taskName = "master_only"
        engine.startTask()
        Files.writeString(fixture.work.resolve("master_only.txt"), "hotfix\n")
        runGit(fixture.work, "add", "master_only.txt")
        runGit(fixture.work, "commit", "-m", "fix: master only")

        ui.mergeTargetChoice = MergeTargetChoice.MASTER
        ui.mergeChoice = MergeToDevelopChoice.DELETE
        val masterOnly = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, masterOnly.status)
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_master_only"))
        runGit(fixture.peer, "fetch", "origin")
        assertEquals(
            runGit(fixture.work, "rev-parse", "master"),
            runGit(fixture.peer, "rev-parse", "origin/master"),
        )

        // 2) Task -> both (develop + master) cleanly
        ui.taskName = "both_clean"
        engine.startTask()
        Files.writeString(fixture.work.resolve("both.txt"), "both\n")
        runGit(fixture.work, "add", "both.txt")
        runGit(fixture.work, "commit", "-m", "feat: both")

        ui.mergeTargetChoice = MergeTargetChoice.BOTH
        ui.mergeChoice = MergeToDevelopChoice.DELETE
        val bothClean = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, bothClean.status)
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_both_clean"))
        runGit(fixture.peer, "fetch", "origin")
        assertEquals(
            runGit(fixture.work, "rev-parse", "develop"),
            runGit(fixture.peer, "rev-parse", "origin/develop"),
        )
        assertEquals(
            runGit(fixture.work, "rev-parse", "master"),
            runGit(fixture.peer, "rev-parse", "origin/master"),
        )

        // 3) Task -> both where develop conflicts first, continueAfterConflict finishes master + deletes branch
        ui.taskName = "both_conflict"
        ui.conflictAction = ConflictPromptChoice.LATER
        engine.startTask()
        Files.writeString(fixture.work.resolve("app.txt"), "from task both\n")
        runGit(fixture.work, "add", "app.txt")
        runGit(fixture.work, "commit", "-m", "fix: task both")

        runGit(fixture.peer, "checkout", "develop")
        runGit(fixture.peer, "pull", "--ff-only", "origin", "develop")
        Files.writeString(fixture.peer.resolve("app.txt"), "from peer dev\n")
        runGit(fixture.peer, "add", "app.txt")
        runGit(fixture.peer, "commit", "-m", "fix: peer dev")
        runGit(fixture.peer, "push", "origin", "develop")

        val conflicted = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.CONFLICT, conflicted.status)
        assertEquals("develop", ui.getPendingConflict()?.targetBranch)
        assertEquals(listOf("master"), ui.getPendingConflict()?.remainingTargets)

        Files.writeString(fixture.work.resolve("app.txt"), "resolved both\n")
        runGit(fixture.work, "add", "app.txt")

        val resumed = engine.continueAfterConflict()
        assertEquals(WorkflowStatus.SUCCESS, resumed.status)
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_both_conflict"))
        assertNull(ui.getPendingConflict())
        runGit(fixture.peer, "fetch", "origin")
        assertEquals(
            runGit(fixture.work, "rev-parse", "master"),
            runGit(fixture.peer, "rev-parse", "origin/master"),
        )

        // 4) Already-merged branch cleanup prompt when 0 ahead
        ui.taskName = "cleanup_after_keep"
        engine.startTask()
        Files.writeString(fixture.work.resolve("cleanup.txt"), "cleanup\n")
        runGit(fixture.work, "add", "cleanup.txt")
        runGit(fixture.work, "commit", "-m", "feat: cleanup")

        ui.mergeTargetChoice = MergeTargetChoice.DEVELOP
        ui.mergeChoice = MergeToDevelopChoice.KEEP
        engine.mergeToDevelop()
        assertEquals("20261119_cleanup_after_keep", git.getCurrentBranch())

        ui.deleteAlreadyMerged = true
        val cleaned = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, cleaned.status)
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_cleanup_after_keep"))
    }

    @Test
    fun `deleteTaskBranch guards protected and dirty states and supports merged (-d) and unmerged (-D) deletion`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi()
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        // Guardrail 1: protected branch blocked
        val blockedProtected = engine.deleteTaskBranch()
        assertEquals(WorkflowStatus.BLOCKED, blockedProtected.status)

        // Guardrail 2: dirty working tree blocked
        ui.taskName = "delete_target"
        engine.startTask()
        Files.writeString(fixture.work.resolve("dirty.txt"), "dirty\n")
        val blockedDirty = engine.deleteTaskBranch()
        assertEquals(WorkflowStatus.BLOCKED, blockedDirty.status)

        // Unmerged commit -> cancel then force delete
        runGit(fixture.work, "add", "dirty.txt")
        runGit(fixture.work, "commit", "-m", "wip: unmerged")

        ui.deleteTaskConfirm = false
        val cancelled = engine.deleteTaskBranch()
        assertEquals(WorkflowStatus.CANCELLED, cancelled.status)
        assertTrue(git.branchExistsLocal("20261119_delete_target"))

        ui.deleteTaskConfirm = true
        val deletedUnmerged = engine.deleteTaskBranch()
        assertEquals(WorkflowStatus.SUCCESS, deletedUnmerged.status)
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_delete_target"))

        // Safe delete (-d) for branch already merged into develop
        ui.taskName = "merged_safe_delete"
        engine.startTask()
        Files.writeString(fixture.work.resolve("merged.txt"), "merged\n")
        runGit(fixture.work, "add", "merged.txt")
        runGit(fixture.work, "commit", "-m", "feat: merged")

        ui.mergeTargetChoice = MergeTargetChoice.DEVELOP
        ui.mergeChoice = MergeToDevelopChoice.KEEP
        engine.mergeToDevelop()
        assertEquals("20261119_merged_safe_delete", git.getCurrentBranch())

        val deletedMerged = engine.deleteTaskBranch()
        assertEquals(WorkflowStatus.SUCCESS, deletedMerged.status)
        assertEquals("develop", git.getCurrentBranch())
        assertFalse(git.branchExistsLocal("20261119_merged_safe_delete"))
    }

    @Test
    fun `startTask can pop auto-stashed edits onto the newly created task branch`(@TempDir root: Path) {
        val fixture = createFixture(root)
        Files.writeString(fixture.work.resolve("app.txt"), "dirty edit to pop\n")

        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "pop_stash_task", dirtyStart = true, popStash = true)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        val started = engine.startTask()
        assertEquals(WorkflowStatus.SUCCESS, started.status)
        assertEquals("20261119_pop_stash_task", git.getCurrentBranch())
        assertEquals("dirty edit to pop\n", Files.readString(fixture.work.resolve("app.txt")))
    }

    @Test
    fun `cleanupMergedBranches deletes only merged non-current non-protected branches`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(
            taskName = "merged_done",
            mergeTargetChoice = MergeTargetChoice.DEVELOP,
            mergeChoice = MergeToDevelopChoice.KEEP,
        )
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        Files.writeString(fixture.work.resolve("a.txt"), "a\n")
        runGit(fixture.work, "add", "a.txt")
        runGit(fixture.work, "commit", "-m", "feat: a")
        engine.mergeToDevelop()

        ui.taskName = "wip_unmerged"
        engine.startTask()
        Files.writeString(fixture.work.resolve("b.txt"), "b\n")
        runGit(fixture.work, "add", "b.txt")
        runGit(fixture.work, "commit", "-m", "wip: b")

        git.ensureLocalBranch("master", "origin")
        git.checkout("develop")

        var offered: List<String> = emptyList()
        ui.selectedBranchesToDelete = { branches ->
            offered = branches
            branches
        }

        val res = engine.cleanupMergedBranches()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertEquals(listOf("20261119_merged_done"), offered)
        assertFalse(git.branchExistsLocal("20261119_merged_done"))
        assertTrue(git.branchExistsLocal("20261119_wip_unmerged"))
        assertTrue(git.branchExistsLocal("develop"))
        assertTrue(git.branchExistsLocal("master"))
    }

    @Test
    fun `detectRecommendedConfig detects develop+master and main-only repositories`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val recDevelop = WorkflowEngine.detectRecommendedConfig(GitRunner(fixture.work))
        assertTrue(recDevelop.useDevelopBranch)
        assertEquals("master", recDevelop.masterBranch)

        val mainOnlyDir = root.resolve("main-only")
        Files.createDirectories(mainOnlyDir)
        runGit(mainOnlyDir, "init")
        runGit(mainOnlyDir, "config", "user.name", "Test")
        runGit(mainOnlyDir, "config", "user.email", "test@example.com")
        runGit(mainOnlyDir, "checkout", "-b", "main")
        Files.writeString(mainOnlyDir.resolve("README.md"), "# hi\n")
        runGit(mainOnlyDir, "add", ".")
        runGit(mainOnlyDir, "commit", "-m", "init")

        val recMain = WorkflowEngine.detectRecommendedConfig(GitRunner(mainOnlyDir))
        assertFalse(recMain.useDevelopBranch)
        assertEquals("main", recMain.masterBranch)
    }

    @Test
    fun `push rejected due to non-fast-forward shows friendly recovery message and keeps task branch`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "push_reject", mergeTargetChoice = MergeTargetChoice.DEVELOP)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        Files.writeString(fixture.work.resolve("task.txt"), "task\n")
        runGit(fixture.work, "add", "task.txt")
        runGit(fixture.work, "commit", "-m", "feat: task")

        // Install a pre-receive hook on bare origin to reject pushes with non-fast-forward message
        val hookFile = fixture.origin.resolve("hooks/pre-receive")
        Files.writeString(
            hookFile,
            "#!/bin/sh\necho '! [rejected] develop -> develop (non-fast-forward)' >&2\nexit 1\n",
        )
        hookFile.toFile().setExecutable(true)

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            engine.mergeToDevelop()
        }
        assertTrue(ex.message.orEmpty().contains("푸시가 거절되었습니다"))
        assertTrue(ex.message.orEmpty().contains("Pull(동기화)"))
        assertTrue(git.branchExistsLocal("20261119_push_reject"))
    }

    @Test
    fun `startTask can fork hotfix branch from master and skips prompt in direct mode`(@TempDir root: Path) {
        val fixture = createFixture(root)
        Files.writeString(fixture.peer.resolve("unreleased.txt"), "only develop\n")
        runGit(fixture.peer, "add", "unreleased.txt")
        runGit(fixture.peer, "commit", "-m", "feat: unreleased on develop")
        runGit(fixture.peer, "push", "origin", "develop")

        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(startBaseChoice = StartBaseChoice.MASTER, taskName = "hotfix_master")
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        val res = engine.startTask()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertEquals("20261119_hotfix_master", git.getCurrentBranch())
        assertFalse(Files.exists(fixture.work.resolve("unreleased.txt")))

        // Direct mode (useDevelopBranch = false) should not call promptStartBaseBranch
        ui.startBasePromptCount = 0
        ui.taskName = "direct_task"
        val directEngine = WorkflowEngine(git, ui, FlowConfig(useDevelopBranch = false)) { fixedDate }
        val directRes = directEngine.startTask()
        assertEquals(WorkflowStatus.SUCCESS, directRes.status)
        assertEquals(0, ui.startBasePromptCount)
    }

    @Test
    fun `startTask uses custom stash message, reports dirty file labels, and supports cancel`(@TempDir root: Path) {
        val fixture = createFixture(root)
        Files.writeString(fixture.work.resolve("app.txt"), "modified line\n")
        Files.writeString(fixture.work.resolve("untracked.txt"), "new untracked file\n")

        val git = GitRunner(fixture.work)

        // 1) Cancelled dirty start should not create a stash
        val cancelUi = ScriptedUi(taskName = "cancelled_task", dirtyStart = false)
        val cancelEngine = WorkflowEngine(git, cancelUi, FlowConfig()) { fixedDate }
        val cancelRes = cancelEngine.startTask()
        assertEquals(WorkflowStatus.CANCELLED, cancelRes.status)
        assertTrue(cancelUi.lastDirtyFiles.contains("[수정] app.txt"))
        assertTrue(cancelUi.lastDirtyFiles.contains("[미추적] untracked.txt"))
        assertEquals("", runGit(fixture.work, "stash", "list"))

        // 2) Custom stash message should appear in git stash list
        val customUi = ScriptedUi(
            taskName = "custom_stash_task",
            dirtyStart = true,
            stashMessage = "wip: login refactor before branch switch",
        )
        val engine = WorkflowEngine(git, customUi, FlowConfig()) { fixedDate }
        val res = engine.startTask()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertEquals("20261119_custom_stash_task", git.getCurrentBranch())
        assertTrue(runGit(fixture.work, "stash", "list").contains("wip: login refactor before branch switch"))
        assertFalse(Files.exists(fixture.work.resolve("untracked.txt")))
    }

    @Test
    fun `mergeToDevelop dirty block message includes detected file names`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "dirty_merge_msg")
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        assertEquals(WorkflowStatus.SUCCESS, engine.startTask().status)
        Files.writeString(fixture.work.resolve("hidden_temp.txt"), "temp\n")

        val blocked = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.BLOCKED, blocked.status)
        assertTrue(blocked.message.contains("[미추적] hidden_temp.txt"))
    }

    // ---- Remote branch deletion safety ----

    private fun commitFile(cwd: Path, file: String, content: String, message: String) {
        Files.writeString(cwd.resolve(file), content)
        runGit(cwd, "add", file)
        runGit(cwd, "commit", "-m", message)
    }

    private fun remoteBranchExists(origin: Path, branch: String): Boolean =
        runCatching { runGit(origin, "show-ref", "--verify", "--quiet", "refs/heads/$branch") }.isSuccess

    /** Makes local `branch` diverge from origin so `pull --ff-only` fails during sync. */
    private fun divergeBranch(fixture: RepoFixture, branch: String) {
        val current = runGit(fixture.work, "symbolic-ref", "--short", "HEAD")
        runGit(fixture.work, "checkout", branch)
        commitFile(fixture.work, "local_$branch.txt", "local only\n", "local: $branch only")
        runGit(fixture.work, "checkout", current)

        runGit(fixture.peer, "fetch", "origin")
        runGit(fixture.peer, "checkout", "-B", branch, "origin/$branch")
        commitFile(fixture.peer, "peer_$branch.txt", "peer only\n", "peer: $branch only")
        runGit(fixture.peer, "push", "origin", branch)
    }

    @Test
    fun `deletes the remote task branch when its tip is already merged into origin develop`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "remote_clean", mergeChoice = MergeToDevelopChoice.DELETE)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        commitFile(fixture.work, "clean.txt", "clean\n", "feat: clean")
        runGit(fixture.work, "push", "-u", "origin", "20261119_remote_clean")

        val res = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertFalse(git.branchExistsLocal("20261119_remote_clean"))
        assertFalse(remoteBranchExists(fixture.origin, "20261119_remote_clean"))
        assertTrue(ui.warningMessages.isEmpty())
    }

    @Test
    fun `keeps the remote task branch when it has commits pushed from elsewhere`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "remote_guard", mergeChoice = MergeToDevelopChoice.DELETE)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        commitFile(fixture.work, "mine.txt", "mine\n", "feat: mine")
        runGit(fixture.work, "push", "-u", "origin", "20261119_remote_guard")

        runGit(fixture.peer, "fetch", "origin")
        runGit(fixture.peer, "checkout", "-b", "20261119_remote_guard", "origin/20261119_remote_guard")
        commitFile(fixture.peer, "theirs.txt", "theirs\n", "feat: pushed from elsewhere")
        runGit(fixture.peer, "push", "origin", "20261119_remote_guard")

        val res = engine.mergeToDevelop()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertFalse(git.branchExistsLocal("20261119_remote_guard"))
        assertTrue(remoteBranchExists(fixture.origin, "20261119_remote_guard"))
        assertTrue(ui.warningMessages.any { it.contains("병합되지 않은 커밋 1개") })
    }

    @Test
    fun `deleteTaskBranch keeps the remote branch when the merge exists only in an unpushed local develop`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "local_only_merge")
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        commitFile(fixture.work, "local.txt", "local\n", "feat: local only merge")
        runGit(fixture.work, "push", "-u", "origin", "20261119_local_only_merge")
        runGit(fixture.work, "checkout", "develop")
        runGit(fixture.work, "merge", "--no-ff", "--no-edit", "20261119_local_only_merge")
        runGit(fixture.work, "checkout", "20261119_local_only_merge")

        val res = engine.deleteTaskBranch()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertFalse(git.branchExistsLocal("20261119_local_only_merge"))
        assertTrue(remoteBranchExists(fixture.origin, "20261119_local_only_merge"))
        assertTrue(ui.warningMessages.any { it.contains("병합되지 않은 커밋") })
    }

    @Test
    fun `cleanupMergedBranches leaves branches without own commits unchecked`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(
            taskName = "merged_done",
            mergeTargetChoice = MergeTargetChoice.DEVELOP,
            mergeChoice = MergeToDevelopChoice.KEEP,
        )
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        commitFile(fixture.work, "a.txt", "a\n", "feat: a")
        engine.mergeToDevelop()
        git.checkout("develop")
        runGit(fixture.work, "branch", "20261119_fresh_start")

        ui.selectedBranchesToDelete = { null }
        val res = engine.cleanupMergedBranches()
        assertEquals(WorkflowStatus.CANCELLED, res.status)
        val byName = ui.lastCleanupCandidates.associateBy { it.branch }
        assertEquals(true, byName["20261119_merged_done"]?.preselected)
        assertEquals(false, byName["20261119_fresh_start"]?.preselected)
        assertTrue(byName["20261119_fresh_start"]?.note != null)
    }

    @Test
    fun `cleanupMergedBranches does not delete remote branches when the remote cannot be synchronized`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(
            taskName = "offline_cleanup",
            mergeTargetChoice = MergeTargetChoice.DEVELOP,
            mergeChoice = MergeToDevelopChoice.KEEP,
        )
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        commitFile(fixture.work, "b.txt", "b\n", "feat: b")
        runGit(fixture.work, "push", "-u", "origin", "20261119_offline_cleanup")
        engine.mergeToDevelop()
        git.checkout("develop")

        runGit(fixture.work, "remote", "set-url", "origin", root.resolve("missing.git").toString())
        val res = engine.cleanupMergedBranches()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertFalse(git.branchExistsLocal("20261119_offline_cleanup"))
        assertTrue(remoteBranchExists(fixture.origin, "20261119_offline_cleanup"))
        assertTrue(ui.warningMessages.any { it.contains("동기화하지 못해") })
    }

    // ---- startTask stash recovery and error restore ----

    private fun dirtySideBranch(fixture: RepoFixture) {
        runGit(fixture.work, "checkout", "-b", "side")
        Files.writeString(fixture.work.resolve("app.txt"), "dirty edit\n")
        Files.writeString(fixture.work.resolve("note.txt"), "untracked\n")
    }

    private fun assertRestoredOnSide(fixture: RepoFixture, git: GitRunner) {
        assertEquals("side", git.getCurrentBranch())
        assertEquals("", runGit(fixture.work, "stash", "list"))
        assertEquals("dirty edit\n", Files.readString(fixture.work.resolve("app.txt")))
        assertEquals("untracked\n", Files.readString(fixture.work.resolve("note.txt")))
    }

    @Test
    fun `restores the auto-stash on the original branch when the task name prompt is cancelled`(@TempDir root: Path) {
        val fixture = createFixture(root)
        dirtySideBranch(fixture)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = null, dirtyStart = true)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        val res = engine.startTask()
        assertEquals(WorkflowStatus.CANCELLED, res.status)
        assertRestoredOnSide(fixture, git)
        assertTrue(ui.infoMessages.any { it.contains("다시 복원했습니다") })
    }

    @Test
    fun `restores the auto-stash when moving to an existing branch is cancelled`(@TempDir root: Path) {
        val fixture = createFixture(root)
        dirtySideBranch(fixture)
        runGit(fixture.work, "branch", "20261119_dup_task", "develop")
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "dup_task", dirtyStart = true, existingBranch = false)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        val res = engine.startTask()
        assertEquals(WorkflowStatus.CANCELLED, res.status)
        assertRestoredOnSide(fixture, git)
    }

    @Test
    fun `restores the auto-stash and keeps the original error when syncing the base branch fails`(@TempDir root: Path) {
        val fixture = createFixture(root)
        dirtySideBranch(fixture)
        divergeBranch(fixture, "develop")
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(dirtyStart = true)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            engine.startTask()
        }
        assertTrue(ex.message.orEmpty().contains("분기되어"))
        assertRestoredOnSide(fixture, git)
    }

    @Test
    fun `tells the user where the changes are when restoring onto the task branch is declined`(@TempDir root: Path) {
        val fixture = createFixture(root)
        dirtySideBranch(fixture)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(dirtyStart = true, stashMessage = "wip: keep for later", popStash = false)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        val res = engine.startTask()
        assertEquals(WorkflowStatus.SUCCESS, res.status)
        assertEquals("20261119_login_fix", git.getCurrentBranch())
        assertTrue(runGit(fixture.work, "stash", "list").contains("wip: keep for later"))
        assertTrue(ui.infoMessages.any { it.contains("Stash 'wip: keep for later'") })
    }

    @Test
    fun `mergeToDevelop returns to the task branch when syncing a later target fails`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi(taskName = "restore_on_error", mergeTargetChoice = MergeTargetChoice.BOTH)
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        engine.startTask()
        commitFile(fixture.work, "task.txt", "task\n", "feat: task")
        git.ensureLocalBranch("master", "origin")
        divergeBranch(fixture, "master")

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            engine.mergeToDevelop()
        }
        assertTrue(ex.message.orEmpty().contains("분기되어"))
        assertEquals("20261119_restore_on_error", git.getCurrentBranch())
    }

    @Test
    fun `releaseToMaster returns to the original branch when syncing master fails`(@TempDir root: Path) {
        val fixture = createFixture(root)
        val git = GitRunner(fixture.work)
        val ui = ScriptedUi()
        val engine = WorkflowEngine(git, ui, FlowConfig()) { fixedDate }

        runGit(fixture.work, "checkout", "-b", "side")
        git.ensureLocalBranch("master", "origin")
        divergeBranch(fixture, "master")

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            engine.releaseToMaster()
        }
        assertTrue(ex.message.orEmpty().contains("분기되어"))
        assertEquals("side", git.getCurrentBranch())
    }

    @Test
    fun `aborts an unresponsive remote with a clear timeout message`(@TempDir root: Path) {
        val repo = root.resolve("timeout-repo")
        Files.createDirectories(repo)
        runGit(repo, "init")
        runGit(repo, "remote", "add", "slow", "ssh://git@example.invalid/repo.git")
        // The fake ssh command just hangs, simulating a stalled network or credential prompt.
        runGit(repo, "config", "core.sshCommand", "sh -c \"sleep 5\"")

        val git = GitRunner(repo, networkTimeoutMs = 300)
        val started = System.nanoTime()
        val ex = org.junit.jupiter.api.Assertions.assertThrows(GitRunnerException::class.java) {
            git.fetch("slow")
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(ex.message.orEmpty().contains("초 안에 끝나지 않아"))
        assertTrue(elapsedMs < 4_000, "timeout should abort promptly, took ${elapsedMs}ms")
    }
}
