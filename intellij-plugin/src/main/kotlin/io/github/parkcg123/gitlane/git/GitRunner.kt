package io.github.parkcg123.gitlane.git

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class GitRunnerException(
    message: String,
    val args: List<String>,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
) : RuntimeException(message)

data class GitExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

data class MergeOutcome(
    val ok: Boolean,
    val conflicted: Boolean,
    val conflictedFiles: List<String>,
    val output: String,
)

class GitRunner(
    private val repoRoot: Path,
    /** Timeout for network commands (fetch / pull / push). */
    private val networkTimeoutMs: Long = DEFAULT_NETWORK_TIMEOUT_MS,
) {
    private fun runRaw(vararg args: String): GitExecResult = execute(args.toList(), timeoutMs = 0)

    private fun execute(args: List<String>, timeoutMs: Long): GitExecResult {
        val command = listOf("git") + args
        val process = try {
            ProcessBuilder(command)
                .directory(repoRoot.toFile())
                .apply {
                    environment()["GIT_TERMINAL_PROMPT"] = "0"
                    // Read-only commands (status/diff) must not take the index lock opportunistically,
                    // otherwise background status refreshes can collide with the user's own git commands.
                    environment()["GIT_OPTIONAL_LOCKS"] = "0"
                }
                .start()
        } catch (e: IOException) {
            throw GitRunnerException(
                "git 명령 실행에 실패했습니다: ${e.message}",
                args,
                -1,
                "",
                e.message.orEmpty(),
            )
        }
        // git never needs interactive input here; closing stdin prevents it from waiting on it.
        runCatching { process.outputStream.close() }

        // Drain stdout and stderr concurrently so large outputs cannot deadlock the pipe buffer.
        val stdoutFuture = CompletableFuture.supplyAsync {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }
        val stderrFuture = CompletableFuture.supplyAsync {
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }

        if (timeoutMs > 0) {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                throw GitRunnerException(
                    "원격 작업(git ${args.joinToString(" ")})이 ${timeoutMs / 1000}초 안에 끝나지 않아 중단했습니다. 네트워크 연결이나 인증(SSH 키·자격 증명) 상태를 확인해 주세요.",
                    args,
                    -1,
                    "",
                    "",
                )
            }
        } else {
            process.waitFor()
        }
        val stdout = stdoutFuture.join()
        val stderr = stderrFuture.join()
        return GitExecResult(process.exitValue(), stdout, stderr)
    }

    private fun runOrThrow(vararg args: String): GitExecResult = checkResult(args.toList(), runRaw(*args))

    private fun runNetworkOrThrow(vararg args: String): GitExecResult =
        checkResult(args.toList(), execute(args.toList(), networkTimeoutMs))

    private fun checkResult(args: List<String>, res: GitExecResult): GitExecResult {
        if (res.exitCode != 0) {
            val detail = (res.stderr.ifBlank { res.stdout }).trim().ifBlank { "exit code ${res.exitCode}" }
            throw GitRunnerException(
                "git ${args.joinToString(" ")} 실패: $detail",
                args,
                res.exitCode,
                res.stdout,
                res.stderr,
            )
        }
        return res
    }

    fun getRepoRoot(): Path {
        return Path.of(runOrThrow("rev-parse", "--show-toplevel").stdout.trim())
    }

    fun getCurrentBranch(): String? {
        val res = runRaw("symbolic-ref", "--quiet", "--short", "HEAD")
        if (res.exitCode == 0) {
            return res.stdout.trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    fun listLocalBranches(): List<String> {
        return runOrThrow("for-each-ref", "--format=%(refname:short)", "refs/heads/")
            .stdout
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    fun isMergeInProgress(): Boolean {
        return runRaw("rev-parse", "--verify", "-q", "MERGE_HEAD").exitCode == 0
    }

    fun isRebaseInProgress(): Boolean {
        val gitDir = Path.of(runOrThrow("rev-parse", "--git-dir").stdout.trim())
        val resolved = if (gitDir.isAbsolute) gitDir else repoRoot.resolve(gitDir)
        return Files.exists(resolved.resolve("rebase-merge")) || Files.exists(resolved.resolve("rebase-apply"))
    }

    fun getConflictedFiles(): List<String> {
        return runOrThrow("diff", "-z", "--name-only", "--diff-filter=U")
            .stdout
            .split('\u0000')
            .filter { it.isNotEmpty() }
    }

    fun getUncommittedChanges(): List<String> {
        val stdout = runOrThrow("status", "--porcelain=v1", "-z").stdout
        if (stdout.isEmpty()) {
            return emptyList()
        }
        val tokens = stdout.split('\u0000')
        val changes = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            i += 1
            if (token.length < 4) {
                continue
            }
            val xy = token.substring(0, 2)
            val path = token.substring(3)
            var displayPath = path
            if (xy[0] == 'R' || xy[0] == 'C' || xy[1] == 'R' || xy[1] == 'C') {
                val origPath = tokens.getOrNull(i).orEmpty()
                i += 1
                if (origPath.isNotEmpty()) {
                    displayPath = "$origPath -> $path"
                }
            }
            val label = when {
                xy == "??" -> "[미추적]"
                xy.contains('U') || xy == "AA" || xy == "DD" -> "[충돌]"
                xy.contains('A') -> "[추가]"
                xy.contains('D') -> "[삭제]"
                xy.contains('R') -> "[이름변경]"
                xy.contains('C') -> "[복사]"
                else -> "[수정]"
            }
            changes.add("$label $displayPath")
        }
        return changes
    }

    fun hasUncommittedChanges(): Boolean {
        return getUncommittedChanges().isNotEmpty()
    }

    fun hasRemote(remote: String): Boolean {
        return runRaw("remote", "get-url", remote).exitCode == 0
    }

    fun branchExistsLocal(branch: String): Boolean {
        return runRaw("show-ref", "--verify", "--quiet", "refs/heads/$branch").exitCode == 0
    }

    fun branchExistsRemote(remote: String, branch: String): Boolean {
        return runRaw("show-ref", "--verify", "--quiet", "refs/remotes/$remote/$branch").exitCode == 0
    }

    fun fetch(remote: String) {
        runNetworkOrThrow("fetch", remote, "--prune")
    }

    /**
     * Ensures a local branch exists, creating a tracking branch from remote if missing locally.
     */
    fun ensureLocalBranch(branch: String, remote: String): Boolean {
        if (branchExistsLocal(branch)) {
            return true
        }
        if (hasRemote(remote) && branchExistsRemote(remote, branch)) {
            runOrThrow("branch", "--track", branch, "$remote/$branch")
            return true
        }
        return false
    }

    fun checkout(branch: String) {
        runOrThrow("checkout", branch)
    }

    fun checkoutNewBranch(branch: String) {
        runOrThrow("checkout", "-b", branch)
    }

    fun pullFastForwardOnly(remote: String, branch: String) {
        runNetworkOrThrow("pull", "--ff-only", remote, branch)
    }

    fun getStashHeadOid(): String? {
        val res = runRaw("rev-parse", "--verify", "-q", "refs/stash")
        if (res.exitCode != 0) {
            return null
        }
        return res.stdout.trim().takeIf { it.isNotEmpty() }
    }

    /**
     * Stashes tracked + untracked changes. Returns the new stash commit id, or null when nothing was stashed.
     */
    fun stashPush(message: String): String? {
        val before = getStashHeadOid()
        runOrThrow("stash", "push", "-u", "-m", message)
        val after = getStashHeadOid()
        return if (after != null && after != before) after else null
    }

    fun stashPop() {
        runOrThrow("stash", "pop")
    }

    fun merge(branch: String, noFastForward: Boolean): MergeOutcome {
        val args = buildList {
            add("merge")
            if (noFastForward) add("--no-ff")
            add("--no-edit")
            add(branch)
        }
        val res = runRaw(*args.toTypedArray())
        val output = "${res.stdout}\n${res.stderr}".trim()

        if (res.exitCode == 0) {
            return MergeOutcome(ok = true, conflicted = false, conflictedFiles = emptyList(), output = output)
        }

        val merging = isMergeInProgress()
        val conflicts = getConflictedFiles()
        if (merging || conflicts.isNotEmpty()) {
            return MergeOutcome(ok = false, conflicted = true, conflictedFiles = conflicts, output = output)
        }

        throw GitRunnerException("git ${args.joinToString(" ")} 실패: $output", args, res.exitCode, res.stdout, res.stderr)
    }

    fun mergeAbort() {
        runOrThrow("merge", "--abort")
    }

    fun commitMerge() {
        runOrThrow("commit", "--no-edit")
    }

    fun push(remote: String, branch: String) {
        runNetworkOrThrow("push", "-u", remote, branch)
    }

    fun deleteLocalBranch(branch: String, force: Boolean = false) {
        runOrThrow("branch", if (force) "-D" else "-d", branch)
    }

    fun deleteRemoteBranch(remote: String, branch: String) {
        runNetworkOrThrow("push", remote, "--delete", branch)
    }

    fun getAheadCommits(base: String, head: String): List<String> {
        return runOrThrow("log", "--oneline", "$base..$head")
            .stdout
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    /**
     * Returns true when `branch` (already contained in `base`) sits on the first-parent chain of `base`,
     * i.e. the branch has no commits of its own (freshly created, or fast-forward merged).
     * A branch merged with a merge commit (`--no-ff`) is reached only through a second parent and returns false.
     */
    fun isOnFirstParentChain(base: String, branch: String): Boolean {
        val commits = runOrThrow("rev-list", "--first-parent", base, "^$branch")
            .stdout
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (commits.isEmpty()) {
            return true
        }
        val parent = runRaw("rev-parse", "--verify", "-q", "${commits.last()}^1")
        val tip = runRaw("rev-parse", "--verify", "-q", "$branch^{commit}")
        if (parent.exitCode != 0 || tip.exitCode != 0) {
            return false
        }
        return parent.stdout.trim() == tip.stdout.trim()
    }

    companion object {
        const val DEFAULT_NETWORK_TIMEOUT_MS: Long = 120_000

        fun hasMergeHeadFile(startPath: Path): Boolean {
            val gitDir = resolveGitDir(startPath) ?: return false
            return Files.isRegularFile(gitDir.resolve("MERGE_HEAD"))
        }

        fun getCurrentBranchFast(startPath: Path): String? {
            val gitDir = resolveGitDir(startPath) ?: return null
            val headFile = gitDir.resolve("HEAD")
            if (!Files.isRegularFile(headFile)) {
                return null
            }
            return runCatching {
                val content = Files.readString(headFile, StandardCharsets.UTF_8).trim()
                val prefix = "ref: refs/heads/"
                if (content.startsWith(prefix)) {
                    content.removePrefix(prefix).trim().takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            }.getOrNull()
        }

        private fun resolveGitDir(startPath: Path): Path? {
            var current: Path? = startPath.toAbsolutePath().normalize()
            var depth = 0
            while (current != null && depth < 64) {
                val dotGit = current.resolve(".git")
                if (Files.isDirectory(dotGit)) {
                    return dotGit
                }
                if (Files.isRegularFile(dotGit)) {
                    return resolveGitDirFromFile(current, dotGit)
                }
                current = current.parent
                depth++
            }
            return null
        }

        private fun resolveGitDirFromFile(repoDir: Path, dotGitFile: Path): Path? {
            return runCatching {
                val firstLine = Files.readAllLines(dotGitFile, StandardCharsets.UTF_8)
                    .firstOrNull { it.isNotBlank() }
                    ?.trim()
                    ?: return@runCatching null
                if (!firstLine.startsWith("gitdir:", ignoreCase = true)) {
                    return@runCatching null
                }
                val rawTarget = firstLine.substringAfter(":").trim()
                if (rawTarget.isEmpty()) {
                    return@runCatching null
                }
                val targetPath = Path.of(rawTarget)
                if (targetPath.isAbsolute) targetPath.normalize() else repoDir.resolve(targetPath).normalize()
            }.getOrNull()
        }
    }
}
