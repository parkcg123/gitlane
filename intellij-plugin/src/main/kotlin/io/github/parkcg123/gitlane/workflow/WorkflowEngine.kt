package io.github.parkcg123.gitlane.workflow

import io.github.parkcg123.gitlane.config.FlowConfig
import io.github.parkcg123.gitlane.git.GitRunner
import io.github.parkcg123.gitlane.git.GitRunnerException
import io.github.parkcg123.gitlane.naming.BranchNamer
import java.time.LocalDate

enum class WorkflowStatus {
    SUCCESS,
    CANCELLED,
    BLOCKED,
    CONFLICT,
    NOOP,
}

enum class MergeTargetChoice {
    DEVELOP,
    MASTER,
    BOTH,
    CANCEL,
}

enum class StartBaseChoice {
    DEVELOP,
    MASTER,
    CANCEL,
}

enum class MergeToDevelopChoice {
    DELETE,
    KEEP,
    CANCEL,
}

enum class ConflictPromptChoice {
    OPEN,
    ABORT,
    LATER,
}

data class WorkflowResult(
    val status: WorkflowStatus,
    val message: String,
    val branch: String? = null,
    val conflictedFiles: List<String> = emptyList(),
)

data class BranchCleanupCandidate(
    val branch: String,
    /** Whether the branch should be checked by default in the selection UI. */
    val preselected: Boolean,
    /** Optional hint shown next to the branch (e.g. why it is not preselected). */
    val note: String? = null,
)

const val NO_OWN_COMMITS_NOTE = "자체 커밋 없음 (새 브랜치이거나 fast-forward 병합)"

internal sealed interface RemoteCleanupOutcome {
    data object None : RemoteCleanupOutcome
    data object Deleted : RemoteCleanupOutcome
    data class KeptUnmerged(val aheadCount: Int) : RemoteCleanupOutcome
    data object KeptUnverified : RemoteCleanupOutcome
    data class Failed(val detail: String) : RemoteCleanupOutcome
}

internal data class StashRef(val oid: String, val name: String)

interface WorkflowUi {
    fun promptStartBaseBranch(developBranch: String, masterBranch: String): StartBaseChoice
    fun promptTaskName(datePrefix: String): String?
    fun promptDirtyStartStashMessage(changedFiles: List<String>, defaultMessage: String): String?
    fun confirmPopStash(taskBranch: String): Boolean
    fun confirmExistingBranch(branchName: String): Boolean
    fun promptMergeTarget(taskBranch: String, developBranch: String, masterBranch: String): MergeTargetChoice
    fun confirmMergeToDevelop(
        taskBranch: String,
        developBranch: String,
        commitCount: Int,
        aheadCommits: List<String>,
    ): MergeToDevelopChoice
    fun confirmDeleteAlreadyMergedBranch(taskBranch: String, targetSummary: String): Boolean
    fun confirmDeleteTaskBranch(taskBranch: String, unmergedCommitCount: Int, returnBranch: String): Boolean
    fun promptSelectBranchesToDelete(candidates: List<BranchCleanupCandidate>): List<String>?
    fun confirmReleaseToMaster(developBranch: String, masterBranch: String, aheadCommits: List<String>): Boolean
    fun confirmAbortMerge(targetBranch: String): Boolean
    fun promptConflictAction(context: PendingConflictContext, conflictedFiles: List<String>): ConflictPromptChoice
    fun showInfo(message: String)
    fun showWarning(message: String)
    fun showError(message: String)
    fun openConflictedFiles(files: List<String>)
    fun getPendingConflict(): PendingConflictContext?
    fun setPendingConflict(context: PendingConflictContext?)
}

class WorkflowEngine(
    private val git: GitRunner,
    private val ui: WorkflowUi,
    private val config: FlowConfig,
    private val todayProvider: () -> LocalDate = { LocalDate.now() },
) {
    private fun formatDirtyFilesPreview(files: List<String>, maxItems: Int): String {
        val preview = files.take(maxItems).joinToString("\n") { "- $it" }
        return if (files.size > maxItems) {
            "$preview\n- ... 외 ${files.size - maxItems}개"
        } else {
            preview
        }
    }

    private fun buildDefaultStashMessage(currentBranch: String?, today: LocalDate): String {
        val branch = currentBranch ?: "HEAD"
        val date = BranchNamer.formatLocalDate(today)
        return "gitlane: auto-stash ($branch, $date)"
    }

    private fun buildDirtyBlockedMessage(changedFiles: List<String>): String {
        return "커밋되지 않은 변경사항이 있습니다. 먼저 커밋하거나 Stash한 뒤 다시 시도해 주세요.\n감지된 항목:\n${formatDirtyFilesPreview(changedFiles, 5)}"
    }

    private fun checkInProgressState(): WorkflowResult? {
        if (git.isMergeInProgress()) {
            val msg = "진행 중인 머지가 있습니다. 먼저 충돌을 해결하거나 머지를 취소해 주세요."
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }
        if (git.isRebaseInProgress()) {
            val msg = "진행 중인 리베이스가 있습니다. 먼저 리베이스를 완료하거나 중단해 주세요."
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }
        return null
    }

    private fun syncBranch(branch: String) {
        val hasRemote = git.hasRemote(config.remote)
        if (hasRemote) {
            git.fetch(config.remote)
        }

        val exists = git.ensureLocalBranch(branch, config.remote)
        if (!exists) {
            throw IllegalStateException("브랜치 '$branch'를 로컬 또는 원격('${config.remote}')에서 찾을 수 없습니다.")
        }

        git.checkout(branch)

        if (hasRemote && git.branchExistsRemote(config.remote, branch)) {
            try {
                git.pullFastForwardOnly(config.remote, branch)
            } catch (e: GitRunnerException) {
                val detail = e.message.orEmpty()
                if (detail.contains("fast-forward", ignoreCase = true) || detail.contains("diverg", ignoreCase = true)) {
                    throw IllegalStateException(
                        "로컬 '$branch' 브랜치가 원격('${config.remote}/$branch')과 분기되어 자동 최신화(--ff-only)할 수 없습니다. 로컬 변경을 정리하거나 수동으로 동기화한 뒤 다시 시도해 주세요.",
                        e,
                    )
                }
                throw e
            }
        }
    }

    private fun pushIfRemoteExists(branch: String): Boolean {
        if (git.hasRemote(config.remote)) {
            try {
                git.push(config.remote, branch)
            } catch (e: GitRunnerException) {
                val detail = e.message.orEmpty()
                if (detail.contains("non-fast-forward", ignoreCase = true) ||
                    detail.contains("fetch first", ignoreCase = true) ||
                    detail.contains("rejected", ignoreCase = true)
                ) {
                    throw IllegalStateException(
                        "로컬 '$branch' 병합은 완료되었으나 원격('${config.remote}/$branch')에 다른 팀원의 새 커밋이 있어 푸시가 거절되었습니다. '$branch'에서 최신 원격을 Pull(동기화)한 뒤 다시 푸시해 주세요.",
                        e,
                    )
                }
                throw e
            }
            return true
        }
        return false
    }

    /**
     * Fetches the remote when present. Returns false when a remote exists but could not be synchronized.
     */
    private fun tryFetchRemote(): Boolean {
        if (!git.hasRemote(config.remote)) {
            return true
        }
        return try {
            git.fetch(config.remote)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Deletes the local task branch, then deletes the remote branch only when its tip is already contained
     * in one of the merged base branches on the remote (so commits pushed from elsewhere are never lost).
     *
     * @param force `-D` instead of `-d`; the user explicitly confirmed deleting unmerged work (local and remote).
     * @param mergedInto base branches the task branch was merged into.
     * @param remoteVerified false when the remote could not be synchronized, so its state cannot be trusted.
     */
    private fun cleanupTaskBranch(
        taskBranch: String,
        force: Boolean,
        mergedInto: List<String>,
        remoteVerified: Boolean = true,
    ): RemoteCleanupOutcome {
        git.deleteLocalBranch(taskBranch, force)

        val remote = config.remote
        if (!git.hasRemote(remote) || !git.branchExistsRemote(remote, taskBranch)) {
            return RemoteCleanupOutcome.None
        }

        if (!force) {
            if (!remoteVerified) {
                return RemoteCleanupOutcome.KeptUnverified
            }
            val remoteRef = "$remote/$taskBranch"
            var minAhead: Int? = null
            for (base in mergedInto) {
                if (!git.branchExistsRemote(remote, base)) {
                    continue
                }
                val ahead = git.getAheadCommits("$remote/$base", remoteRef).size
                minAhead = minOf(minAhead ?: ahead, ahead)
                if (ahead == 0) {
                    break
                }
            }
            when {
                minAhead == null -> return RemoteCleanupOutcome.KeptUnverified
                minAhead > 0 -> return RemoteCleanupOutcome.KeptUnmerged(minAhead)
            }
        }

        return try {
            git.deleteRemoteBranch(remote, taskBranch)
            RemoteCleanupOutcome.Deleted
        } catch (e: Exception) {
            RemoteCleanupOutcome.Failed(e.message ?: e::class.java.simpleName)
        }
    }

    private fun describeRemoteCleanup(taskBranch: String, outcome: RemoteCleanupOutcome): String? {
        val remoteRef = "${config.remote}/$taskBranch"
        return when (outcome) {
            is RemoteCleanupOutcome.KeptUnmerged ->
                "원격 '$remoteRef'에 병합되지 않은 커밋 ${outcome.aheadCount}개가 있어 원격 브랜치는 삭제하지 않았습니다. 다른 곳에서 푸시한 작업인지 확인해 주세요."
            RemoteCleanupOutcome.KeptUnverified ->
                "원격 '$remoteRef'의 병합 여부를 확인할 수 없어(원격 동기화 실패 또는 원격 기준 브랜치 없음) 원격 브랜치는 삭제하지 않았습니다."
            is RemoteCleanupOutcome.Failed ->
                "원격 '$remoteRef' 삭제에 실패했습니다: ${outcome.detail}"
            else -> null
        }
    }

    private fun reportRemoteCleanup(taskBranch: String, outcome: RemoteCleanupOutcome) {
        describeRemoteCleanup(taskBranch, outcome)?.let { ui.showWarning(it) }
    }

    private fun restoreBranchIfExists(branch: String?) {
        if (!branch.isNullOrEmpty() && git.branchExistsLocal(branch)) {
            git.checkout(branch)
        }
    }

    /**
     * Best-effort return to the branch the user started from after an unexpected error.
     * Never throws, and never touches an in-progress merge or a dirty working tree.
     */
    private fun restoreBranchAfterError(branch: String?) {
        if (branch.isNullOrEmpty()) {
            return
        }
        try {
            if (git.isMergeInProgress()) return
            if (git.getCurrentBranch() == branch) return
            if (!git.branchExistsLocal(branch)) return
            if (git.getUncommittedChanges().isNotEmpty()) return
            git.checkout(branch)
        } catch (_: Exception) {
            // Keep the original error visible; restoring is only a convenience.
        }
    }

    /**
     * Pops the stash created by startTask, but only if it is still on top of the stash stack.
     * Returns true when the changes were restored.
     */
    private fun popOwnStash(stash: StashRef): Boolean {
        if (git.getStashHeadOid() != stash.oid) {
            ui.showWarning("임시 저장(Stash) 목록이 변경되어 자동 복원하지 않았습니다. Stash '${stash.name}'을(를) 수동으로 복원해 주세요.")
            return false
        }
        return try {
            git.stashPop()
            true
        } catch (e: Exception) {
            val detail = e.message ?: e::class.java.simpleName
            ui.showWarning("임시 저장(Stash) 복원 중 충돌 또는 오류가 발생했습니다. Stash '${stash.name}'은(는) 목록에 남아 있으니 수동으로 확인해 주세요: $detail")
            false
        }
    }

    /**
     * Undoes a cancelled or failed startTask: returns to the original branch and restores the auto-stash there.
     * Never throws.
     */
    private fun restoreAfterAbortedStart(originalBranch: String?, stash: StashRef?) {
        val onOriginal = try {
            if (originalBranch != null) {
                if (git.getCurrentBranch() != originalBranch && git.branchExistsLocal(originalBranch)) {
                    git.checkout(originalBranch)
                }
                git.getCurrentBranch() == originalBranch
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }

        if (stash == null) {
            return
        }

        try {
            if (!onOriginal) {
                ui.showWarning("원래 브랜치로 돌아가지 못해 변경사항을 자동 복원하지 않았습니다. 변경사항은 Stash '${stash.name}'에 보관되어 있습니다.")
                return
            }
            if (popOwnStash(stash)) {
                ui.showInfo("임시 저장(Stash)했던 변경사항을 '$originalBranch' 브랜치에 다시 복원했습니다.")
            }
        } catch (_: Exception) {
            // UI notification failures must not mask the original outcome.
        }
    }

    private fun executeAbort(ctx: PendingConflictContext?): WorkflowResult {
        git.mergeAbort()
        restoreBranchIfExists(ctx?.returnBranch)
        ui.setPendingConflict(null)
        val msg = "머지를 취소하고 원래 상태로 복구했습니다."
        ui.showInfo(msg)
        return WorkflowResult(WorkflowStatus.SUCCESS, msg, branch = ctx?.returnBranch)
    }

    private fun handleMergeConflict(
        context: PendingConflictContext,
        conflictedFiles: List<String>,
    ): WorkflowResult {
        ui.setPendingConflict(context)
        val action = ui.promptConflictAction(context, conflictedFiles)

        if (action == ConflictPromptChoice.ABORT) {
            return executeAbort(context)
        }

        if (action == ConflictPromptChoice.OPEN) {
            ui.openConflictedFiles(conflictedFiles)
        }

        val remaining = if (git.isMergeInProgress()) git.getConflictedFiles() else emptyList()
        val msg = "머지 충돌이 발생했습니다 (${conflictedFiles.size}개 파일). 충돌 해결 후 '충돌 해결 완료'를 실행해 주세요."
        return WorkflowResult(
            status = WorkflowStatus.CONFLICT,
            message = msg,
            branch = context.targetBranch,
            conflictedFiles = remaining,
        )
    }

    /**
     * Action 1: Sync base branch (`develop` or `master` when `useDevelopBranch` is false) and create `YYYYMMDD_<task>` branch.
     */
    fun startTask(): WorkflowResult {
        checkInProgressState()?.let { return it }

        val baseBranch = if (config.useDevelopBranch && config.developBranch != config.masterBranch) {
            when (ui.promptStartBaseBranch(config.developBranch, config.masterBranch)) {
                StartBaseChoice.DEVELOP -> config.developBranch
                StartBaseChoice.MASTER -> config.masterBranch
                StartBaseChoice.CANCEL -> return WorkflowResult(WorkflowStatus.CANCELLED, "작업 시작을 취소했습니다.")
            }
        } else {
            config.taskBaseBranch()
        }

        val originalBranch = git.getCurrentBranch()
        var stash: StashRef? = null
        val changedFiles = git.getUncommittedChanges()
        if (changedFiles.isNotEmpty()) {
            val defaultMessage = buildDefaultStashMessage(originalBranch, todayProvider())
            val rawStashMessage = ui.promptDirtyStartStashMessage(changedFiles, defaultMessage)
                ?: return WorkflowResult(WorkflowStatus.CANCELLED, "작업 시작을 취소했습니다.")
            val stashMessage = rawStashMessage.trim().ifEmpty { defaultMessage }
            val stashOid = git.stashPush(stashMessage)
            if (stashOid == null) {
                val msg = "변경사항을 임시 저장(Stash)하지 못했습니다(예: 서브모듈 변경 등). Git 상태를 직접 확인한 뒤 다시 시도해 주세요.\n${formatDirtyFilesPreview(changedFiles, 5)}"
                ui.showWarning(msg)
                return WorkflowResult(WorkflowStatus.BLOCKED, msg)
            }
            stash = StashRef(stashOid, stashMessage)
        }

        try {
            syncBranch(baseBranch)

            val today = todayProvider()
            val sep = config.separator.ifEmpty { "_" }
            val datePrefix = "${BranchNamer.formatLocalDate(today)}$sep"
            val rawName = ui.promptTaskName(datePrefix)

            if (rawName == null) {
                restoreAfterAbortedStart(originalBranch, stash)
                return WorkflowResult(WorkflowStatus.CANCELLED, "작업 시작을 취소했습니다.")
            }

            val validationError = BranchNamer.validateTaskName(rawName, config.separator)
            if (validationError != null) {
                restoreAfterAbortedStart(originalBranch, stash)
                ui.showError(validationError)
                return WorkflowResult(WorkflowStatus.BLOCKED, validationError)
            }

            val taskBranch = BranchNamer.buildTaskBranchName(rawName, config, today)

            fun tryPopStash() {
                val ownStash = stash ?: return
                if (!ui.confirmPopStash(taskBranch)) {
                    ui.showInfo("변경사항은 Stash '${ownStash.name}'에 보관되어 있습니다. 필요할 때 Stash 목록에서 복원해 주세요.")
                    return
                }
                popOwnStash(ownStash)
            }

            if (git.branchExistsLocal(taskBranch)) {
                if (!ui.confirmExistingBranch(taskBranch)) {
                    restoreAfterAbortedStart(originalBranch, stash)
                    return WorkflowResult(WorkflowStatus.CANCELLED, "작업 시작을 취소했습니다.")
                }
                git.checkout(taskBranch)
                tryPopStash()
                val msg = "기존 작업 브랜치 '${taskBranch}'로 이동했습니다."
                ui.showInfo(msg)
                return WorkflowResult(WorkflowStatus.SUCCESS, msg, branch = taskBranch)
            }

            git.checkoutNewBranch(taskBranch)
            tryPopStash()
            val msg = "새 작업 브랜치 '${taskBranch}'를 '${baseBranch}'에서 생성했습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.SUCCESS, msg, branch = taskBranch)
        } catch (e: Exception) {
            restoreAfterAbortedStart(originalBranch, stash)
            throw e
        }
    }

    private fun resolveSelectedTargets(choice: MergeTargetChoice): List<String> {
        return when (choice) {
            MergeTargetChoice.DEVELOP -> listOf(config.developBranch)
            MergeTargetChoice.MASTER -> listOf(config.masterBranch)
            MergeTargetChoice.BOTH -> if (config.developBranch == config.masterBranch) {
                listOf(config.masterBranch)
            } else {
                listOf(config.developBranch, config.masterBranch)
            }
            MergeTargetChoice.CANCEL -> emptyList()
        }
    }

    private fun executeTaskMergeTargets(
        taskBranch: String,
        targets: List<String>,
        deleteSourceOnComplete: Boolean,
        alreadySynced: Boolean,
        completedTargets: List<String> = emptyList(),
        anyPushedSoFar: Boolean = false,
    ): WorkflowResult {
        val doneTargets = completedTargets.toMutableList()
        var anyPushed = anyPushedSoFar

        for (i in targets.indices) {
            val target = targets[i]
            val remaining = targets.drop(i + 1)

            if (!alreadySynced) {
                syncBranch(target)
                val remainingAhead = git.getAheadCommits(target, taskBranch)
                if (remainingAhead.isEmpty()) {
                    doneTargets.add(target)
                    continue
                }
            } else if (git.getCurrentBranch() != target) {
                git.checkout(target)
            }

            val mergeResult = git.merge(taskBranch, config.useNoFastForwardMerge)
            if (mergeResult.conflicted) {
                val conflictKind = if (target == config.masterBranch) {
                    PendingConflictContext.KIND_MERGE_TO_MASTER
                } else {
                    PendingConflictContext.KIND_MERGE_TO_DEVELOP
                }
                return handleMergeConflict(
                    PendingConflictContext(
                        targetBranch = target,
                        sourceBranch = taskBranch,
                        returnBranch = taskBranch,
                        deleteSourceOnComplete = deleteSourceOnComplete,
                        kind = conflictKind,
                        remainingTargets = remaining,
                    ),
                    mergeResult.conflictedFiles,
                )
            }

            val pushed = pushIfRemoteExists(target)
            anyPushed = anyPushed || pushed
            doneTargets.add(target)
        }

        var finalBranch = targets.last()
        var remoteOutcome: RemoteCleanupOutcome = RemoteCleanupOutcome.None
        if (deleteSourceOnComplete) {
            // Delete while HEAD is still on the merged target so `git branch -d` succeeds even for master-only merges.
            remoteOutcome = cleanupTaskBranch(taskBranch, force = false, mergedInto = doneTargets)
            if (
                config.useDevelopBranch &&
                config.returnToDevelopAfterRelease &&
                finalBranch == config.masterBranch &&
                git.branchExistsLocal(config.developBranch)
            ) {
                git.checkout(config.developBranch)
                finalBranch = config.developBranch
            }
        } else {
            git.checkout(taskBranch)
            finalBranch = taskBranch
        }

        ui.setPendingConflict(null)
        val targetsLabel = doneTargets.joinToString(" + ")
        val pushSuffix = if (anyPushed) " 및 푸시" else " (로컬 전용)"
        val branchSuffix = if (deleteSourceOnComplete) {
            ", '$taskBranch' 삭제"
        } else {
            ", '$taskBranch' 유지"
        }
        val msg = "'$taskBranch' → '$targetsLabel' 병합${pushSuffix} 완료$branchSuffix"
        ui.showInfo(msg)
        reportRemoteCleanup(taskBranch, remoteOutcome)
        return WorkflowResult(
            status = WorkflowStatus.SUCCESS,
            message = msg,
            branch = finalBranch,
        )
    }

    /**
     * Action 2: Merge current task branch into selected target branch(es) (`develop`, `master`, or both) and optionally delete it.
     */
    fun mergeToDevelop(): WorkflowResult {
        checkInProgressState()?.let { return it }

        val actionLabel = if (config.useDevelopBranch) "작업 반영" else "운영 반영"

        val taskBranch = git.getCurrentBranch()
        if (taskBranch == null) {
            val msg = "Detached HEAD 상태에서는 ${actionLabel}을 진행할 수 없습니다."
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        if (BranchNamer.isProtectedBranch(taskBranch, config)) {
            val msg = "보호 브랜치('$taskBranch')에서는 ${actionLabel}을 실행할 수 없습니다. 작업 브랜치로 이동해 주세요."
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        val dirtyFiles = git.getUncommittedChanges()
        if (dirtyFiles.isNotEmpty()) {
            val msg = buildDirtyBlockedMessage(dirtyFiles)
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        val selectedTargets = if (config.useDevelopBranch) {
            val targetChoice = ui.promptMergeTarget(taskBranch, config.developBranch, config.masterBranch)
            if (targetChoice == MergeTargetChoice.CANCEL) {
                return WorkflowResult(WorkflowStatus.CANCELLED, "${actionLabel}을 취소했습니다.", branch = taskBranch)
            }
            resolveSelectedTargets(targetChoice)
        } else {
            listOf(config.masterBranch)
        }

        return try {
            mergeTaskIntoTargets(taskBranch, selectedTargets, actionLabel)
        } catch (e: Exception) {
            restoreBranchAfterError(taskBranch)
            throw e
        }
    }

    private fun mergeTaskIntoTargets(
        taskBranch: String,
        selectedTargets: List<String>,
        actionLabel: String,
    ): WorkflowResult {
        val targetCounts = selectedTargets.map { target ->
            syncBranch(target)
            target to git.getAheadCommits(target, taskBranch)
        }

        val effectiveTargets = targetCounts.filter { it.second.isNotEmpty() }
        if (effectiveTargets.isEmpty()) {
            val targetSummary = selectedTargets.joinToString(" + ")
            if (ui.confirmDeleteAlreadyMergedBranch(taskBranch, targetSummary)) {
                val landingBranch = if (config.useDevelopBranch && selectedTargets.contains(config.developBranch)) {
                    config.developBranch
                } else {
                    selectedTargets.first()
                }
                if (git.getCurrentBranch() != landingBranch) {
                    git.checkout(landingBranch)
                }
                val remoteOutcome = cleanupTaskBranch(taskBranch, force = false, mergedInto = selectedTargets)
                val msg = "'$taskBranch'는 이미 '$targetSummary'에 반영되어 있어 브랜치를 삭제했습니다."
                ui.showInfo(msg)
                reportRemoteCleanup(taskBranch, remoteOutcome)
                return WorkflowResult(WorkflowStatus.SUCCESS, msg, branch = landingBranch)
            }

            git.checkout(taskBranch)
            val msg = "${targetSummary}에 병합할 새 커밋이 없습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.NOOP, msg, branch = taskBranch)
        }

        val effectiveBranches = effectiveTargets.map { it.first }
        val previewTarget = effectiveTargets.maxBy { it.second.size }
        val maxCommitCount = previewTarget.second.size
        val choice = ui.confirmMergeToDevelop(
            taskBranch,
            effectiveBranches.joinToString(" + "),
            maxCommitCount,
            previewTarget.second,
        )
        if (choice == MergeToDevelopChoice.CANCEL) {
            git.checkout(taskBranch)
            return WorkflowResult(WorkflowStatus.CANCELLED, "${actionLabel}을 취소했습니다.", branch = taskBranch)
        }

        return executeTaskMergeTargets(
            taskBranch = taskBranch,
            targets = effectiveBranches,
            deleteSourceOnComplete = choice == MergeToDevelopChoice.DELETE,
            alreadySynced = true,
        )
    }

    /**
     * Standalone Action: Delete current non-protected task branch (safe `-d` if merged, warning + `-D` if unmerged).
     */
    fun deleteTaskBranch(): WorkflowResult {
        checkInProgressState()?.let { return it }

        val taskBranch = git.getCurrentBranch()
        if (taskBranch == null) {
            val msg = "Detached HEAD 상태에서는 브랜치 삭제를 진행할 수 없습니다."
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        if (BranchNamer.isProtectedBranch(taskBranch, config)) {
            val msg = "보호 브랜치('$taskBranch')는 삭제할 수 없습니다."
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        val dirtyFiles = git.getUncommittedChanges()
        if (dirtyFiles.isNotEmpty()) {
            val msg = buildDirtyBlockedMessage(dirtyFiles)
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        val candidateBases = if (config.useDevelopBranch) {
            listOf(config.developBranch, config.masterBranch)
        } else {
            listOf(config.masterBranch)
        }

        val remoteVerified = tryFetchRemote()

        val mergedTarget = candidateBases.firstOrNull { candidate ->
            git.branchExistsLocal(candidate) && git.getAheadCommits(candidate, taskBranch).isEmpty()
        }

        val preferredBase = config.taskBaseBranch()
        val returnBranch = when {
            git.branchExistsLocal(preferredBase) -> preferredBase
            else -> candidateBases.firstOrNull { git.branchExistsLocal(it) }
                ?: if (git.ensureLocalBranch(preferredBase, config.remote)) {
                    preferredBase
                } else {
                    throw IllegalStateException("복귀할 기준 브랜치('$preferredBase')를 찾을 수 없습니다.")
                }
        }

        val unmergedCommitCount = if (mergedTarget != null) {
            0
        } else {
            git.getAheadCommits(returnBranch, taskBranch).size
        }

        if (!ui.confirmDeleteTaskBranch(taskBranch, unmergedCommitCount, returnBranch)) {
            return WorkflowResult(WorkflowStatus.CANCELLED, "브랜치 삭제를 취소했습니다.", branch = taskBranch)
        }

        val remoteOutcome = if (mergedTarget != null) {
            git.checkout(mergedTarget)
            val outcome = cleanupTaskBranch(
                taskBranch,
                force = false,
                mergedInto = candidateBases,
                remoteVerified = remoteVerified,
            )
            if (returnBranch != mergedTarget) {
                git.checkout(returnBranch)
            }
            outcome
        } else {
            git.checkout(returnBranch)
            cleanupTaskBranch(
                taskBranch,
                force = true,
                mergedInto = candidateBases,
                remoteVerified = remoteVerified,
            )
        }

        val msg = "'$taskBranch' 브랜치를 삭제하고 '$returnBranch'로 이동했습니다."
        ui.showInfo(msg)
        reportRemoteCleanup(taskBranch, remoteOutcome)
        return WorkflowResult(WorkflowStatus.SUCCESS, msg, branch = returnBranch)
    }

    /**
     * Action 3: Merge verified develop branch into master and push.
     */
    fun releaseToMaster(): WorkflowResult {
        checkInProgressState()?.let { return it }

        if (!config.useDevelopBranch) {
            val msg = "현재 저장소는 develop 브랜치를 사용하지 않는 모드(useDevelopBranch: false)입니다. 작업 브랜치에서 운영 바로 반영을 실행해 주세요."
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        val dirtyFiles = git.getUncommittedChanges()
        if (dirtyFiles.isNotEmpty()) {
            val msg = buildDirtyBlockedMessage(dirtyFiles)
            ui.showWarning(msg)
            return WorkflowResult(WorkflowStatus.BLOCKED, msg)
        }

        val originalBranch = git.getCurrentBranch()
        return try {
            releaseDevelopIntoMaster(originalBranch)
        } catch (e: Exception) {
            restoreBranchAfterError(originalBranch)
            throw e
        }
    }

    private fun releaseDevelopIntoMaster(originalBranch: String?): WorkflowResult {
        syncBranch(config.developBranch)
        syncBranch(config.masterBranch)

        val aheadCommits = git.getAheadCommits(config.masterBranch, config.developBranch)
        val restoreTarget = if (originalBranch != null && originalBranch != config.masterBranch) {
            originalBranch
        } else {
            config.developBranch
        }

        if (aheadCommits.isEmpty()) {
            restoreBranchIfExists(restoreTarget)
            val msg = "${config.masterBranch}에 반영할 새 커밋이 없습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.NOOP, msg, branch = restoreTarget)
        }

        if (!ui.confirmReleaseToMaster(config.developBranch, config.masterBranch, aheadCommits)) {
            restoreBranchIfExists(restoreTarget)
            return WorkflowResult(WorkflowStatus.CANCELLED, "운영 반영을 취소했습니다.", branch = restoreTarget)
        }

        val mergeResult = git.merge(config.developBranch, config.useNoFastForwardMerge)
        if (mergeResult.conflicted) {
            return handleMergeConflict(
                PendingConflictContext(
                    targetBranch = config.masterBranch,
                    sourceBranch = config.developBranch,
                    returnBranch = originalBranch ?: config.developBranch,
                    deleteSourceOnComplete = false,
                    kind = PendingConflictContext.KIND_RELEASE_TO_MASTER,
                ),
                mergeResult.conflictedFiles,
            )
        }

        val pushed = pushIfRemoteExists(config.masterBranch)
        val finalBranch = if (config.returnToDevelopAfterRelease) {
            git.checkout(config.developBranch)
            config.developBranch
        } else {
            config.masterBranch
        }

        ui.setPendingConflict(null)
        val pushSuffix = if (pushed) " 및 푸시" else " (로컬 전용)"
        val msg = "'${config.developBranch}' → '${config.masterBranch}' 운영 반영${pushSuffix} 완료"
        ui.showInfo(msg)
        return WorkflowResult(WorkflowStatus.SUCCESS, msg, branch = finalBranch)
    }

    /**
     * Conflict Action: Open merge tool for currently conflicted files.
     */
    fun openConflictResolver(): WorkflowResult {
        if (!git.isMergeInProgress()) {
            ui.setPendingConflict(null)
            val msg = "진행 중인 머지 충돌이 없습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.NOOP, msg)
        }

        val conflictedFiles = git.getConflictedFiles()
        if (conflictedFiles.isEmpty()) {
            val msg = "남아 있는 충돌 파일이 없습니다. '충돌 해결 완료'를 실행해 주세요."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.SUCCESS, msg)
        }

        ui.openConflictedFiles(conflictedFiles)
        val remaining = if (git.isMergeInProgress()) git.getConflictedFiles() else emptyList()
        return if (remaining.isEmpty()) {
            WorkflowResult(
                status = WorkflowStatus.SUCCESS,
                message = "모든 충돌이 해결되었습니다.",
            )
        } else {
            WorkflowResult(
                status = WorkflowStatus.CONFLICT,
                message = "아직 해결되지 않은 충돌 파일이 ${remaining.size}개 있습니다.",
                conflictedFiles = remaining,
            )
        }
    }

    /**
     * Conflict Action: Complete merge commit and push after user resolves conflicts.
     */
    fun continueAfterConflict(): WorkflowResult {
        if (!git.isMergeInProgress()) {
            ui.setPendingConflict(null)
            val msg = "진행 중인 머지가 없습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.NOOP, msg)
        }

        val conflictedFiles = git.getConflictedFiles()
        if (conflictedFiles.isNotEmpty()) {
            val msg = "아직 해결되지 않은 충돌 파일이 ${conflictedFiles.size}개 있습니다. 모든 충돌을 해결하고 저장(Stage)한 뒤 다시 실행해 주세요."
            ui.showWarning(msg)
            ui.openConflictedFiles(conflictedFiles)
            return WorkflowResult(
                status = WorkflowStatus.CONFLICT,
                message = msg,
                conflictedFiles = conflictedFiles,
            )
        }

        val ctx = ui.getPendingConflict()
        val currentBranch = git.getCurrentBranch()
        val targetBranch = ctx?.targetBranch ?: currentBranch

        git.commitMerge()
        val pushed = targetBranch?.let { pushIfRemoteExists(it) } ?: false

        if (
            (
                ctx?.kind == PendingConflictContext.KIND_MERGE_TO_DEVELOP ||
                    ctx?.kind == PendingConflictContext.KIND_MERGE_TO_MASTER
            ) &&
            ctx.remainingTargets.isNotEmpty()
        ) {
            ui.setPendingConflict(null)
            return executeTaskMergeTargets(
                taskBranch = ctx.sourceBranch,
                targets = ctx.remainingTargets,
                deleteSourceOnComplete = ctx.deleteSourceOnComplete,
                alreadySynced = false,
                completedTargets = listOfNotNull(targetBranch),
                anyPushedSoFar = pushed,
            )
        }

        var finalBranch = targetBranch
        var remoteOutcome: RemoteCleanupOutcome = RemoteCleanupOutcome.None
        if (
            ctx?.kind == PendingConflictContext.KIND_MERGE_TO_DEVELOP ||
            ctx?.kind == PendingConflictContext.KIND_MERGE_TO_MASTER
        ) {
            if (ctx.deleteSourceOnComplete) {
                remoteOutcome = cleanupTaskBranch(
                    ctx.sourceBranch,
                    force = false,
                    mergedInto = listOfNotNull(targetBranch),
                )
                if (
                    ctx.kind == PendingConflictContext.KIND_MERGE_TO_MASTER &&
                    config.useDevelopBranch &&
                    config.returnToDevelopAfterRelease &&
                    git.branchExistsLocal(config.developBranch)
                ) {
                    git.checkout(config.developBranch)
                    finalBranch = config.developBranch
                }
            } else {
                restoreBranchIfExists(ctx.returnBranch)
                finalBranch = ctx.returnBranch
            }
        } else if (ctx?.kind == PendingConflictContext.KIND_RELEASE_TO_MASTER && config.returnToDevelopAfterRelease) {
            git.checkout(config.developBranch)
            finalBranch = config.developBranch
        }

        ui.setPendingConflict(null)
        val pushSuffix = if (pushed) " 및 푸시" else ""
        val msg = "충돌 해결 후 '${targetBranch ?: "현재 브랜치"}' 병합 커밋${pushSuffix}를 완료했습니다."
        ui.showInfo(msg)
        ctx?.let { reportRemoteCleanup(it.sourceBranch, remoteOutcome) }
        return WorkflowResult(WorkflowStatus.SUCCESS, msg, branch = finalBranch)
    }

    /**
     * Conflict Action: Abort ongoing merge and restore previous branch.
     */
    fun abortMerge(): WorkflowResult {
        if (!git.isMergeInProgress()) {
            ui.setPendingConflict(null)
            val msg = "취소할 머지가 없습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.NOOP, msg)
        }

        val ctx = ui.getPendingConflict()
        val currentBranch = git.getCurrentBranch()
        val targetLabel = ctx?.targetBranch ?: currentBranch ?: "현재 브랜치"

        if (!ui.confirmAbortMerge(targetLabel)) {
            return WorkflowResult(WorkflowStatus.CANCELLED, "머지 취소를 보류했습니다.")
        }

        return executeAbort(ctx)
    }

    /**
     * Bulk Cleanup: Find all non-current, non-protected local branches already merged into develop/master and delete selected ones.
     */
    fun cleanupMergedBranches(): WorkflowResult {
        checkInProgressState()?.let { return it }

        val currentBranch = git.getCurrentBranch()
        val localBranches = git.listLocalBranches()
        val candidateBases = if (config.useDevelopBranch) {
            listOf(config.developBranch, config.masterBranch)
        } else {
            listOf(config.masterBranch)
        }
        val existingBases = candidateBases.filter { git.branchExistsLocal(it) }
        if (existingBases.isEmpty()) {
            val msg = "기준 보호 브랜치를 로컬에서 찾을 수 없어 완료된 브랜치를 판별할 수 없습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.NOOP, msg)
        }

        val remoteVerified = tryFetchRemote()
        if (!remoteVerified) {
            ui.showWarning("원격('${config.remote}')과 동기화하지 못해 이번 정리에서는 원격 브랜치를 삭제하지 않습니다. 로컬 브랜치만 정리합니다.")
        }

        val mergedCandidates = localBranches.mapNotNull { branch ->
            if (branch == currentBranch || BranchNamer.isProtectedBranch(branch, config)) {
                return@mapNotNull null
            }
            val containingBase = existingBases.firstOrNull { base -> git.getAheadCommits(base, branch).isEmpty() }
                ?: return@mapNotNull null
            // A branch without commits of its own (fresh or fast-forwarded) looks "merged" but may be work that
            // has not started yet, so it is offered unchecked.
            if (git.isOnFirstParentChain(containingBase, branch)) {
                BranchCleanupCandidate(branch, preselected = false, note = NO_OWN_COMMITS_NOTE)
            } else {
                BranchCleanupCandidate(branch, preselected = true)
            }
        }

        if (mergedCandidates.isEmpty()) {
            val msg = "정리할 완료된 작업 브랜치가 없습니다."
            ui.showInfo(msg)
            return WorkflowResult(WorkflowStatus.NOOP, msg)
        }

        val selected = ui.promptSelectBranchesToDelete(mergedCandidates)
        if (selected.isNullOrEmpty()) {
            return WorkflowResult(WorkflowStatus.CANCELLED, "브랜치 정리를 취소했습니다.")
        }

        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val remoteNotes = mutableListOf<String>()
        for (branch in selected) {
            try {
                val outcome = cleanupTaskBranch(
                    branch,
                    force = false,
                    mergedInto = existingBases,
                    remoteVerified = remoteVerified,
                )
                deleted.add(branch)
                if (remoteVerified) {
                    describeRemoteCleanup(branch, outcome)?.let { remoteNotes.add(it) }
                }
            } catch (e: Exception) {
                failed.add("$branch (${e.message ?: e::class.java.simpleName})")
            }
        }

        remoteNotes.forEach { ui.showWarning(it) }

        if (failed.isNotEmpty()) {
            val msg = "완료된 작업 브랜치 ${deleted.size}개 정리, ${failed.size}개 실패: ${failed.joinToString(", ")}"
            ui.showWarning(msg)
            return WorkflowResult(
                if (deleted.isNotEmpty()) WorkflowStatus.SUCCESS else WorkflowStatus.BLOCKED,
                msg,
            )
        }

        val msg = "완료된 작업 브랜치 ${deleted.size}개를 정리했습니다."
        ui.showInfo(msg)
        return WorkflowResult(WorkflowStatus.SUCCESS, msg)
    }

    companion object {
        fun detectRecommendedConfig(git: GitRunner, remote: String = "origin"): FlowConfig {
            val hasRemote = git.hasRemote(remote)
            fun branchExists(name: String): Boolean =
                git.branchExistsLocal(name) || (hasRemote && git.branchExistsRemote(remote, name))

            val hasDevelop = branchExists("develop")
            val hasMaster = branchExists("master")
            val hasMain = branchExists("main")
            val masterBranch = when {
                hasMaster -> "master"
                hasMain -> "main"
                else -> "master"
            }
            return FlowConfig(
                useDevelopBranch = hasDevelop,
                developBranch = "develop",
                masterBranch = masterBranch,
                remote = remote,
            )
        }
    }
}
