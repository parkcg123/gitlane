# Changelog

## [0.7.0] - 2026-12-03

### Changed
- Remote task branches are deleted only when their tip is already contained in the merged base branch on the remote (`<remote>/<base>`). If the remote branch has commits pushed from elsewhere, or the merge exists only in an unpushed local base branch, the remote branch is kept and a warning explains why. Remote deletion failures are now reported instead of being silently ignored.
- `deleteTaskBranch` and `cleanupMergedBranches` fetch the remote first; if the remote cannot be synchronized, remote branches are not deleted.
- `cleanupMergedBranches` leaves branches without commits of their own (freshly created or fast-forward merged) unchecked by default, with a hint.
- `① 작업 시작 (startTask)`: when the task is cancelled (task name, existing-branch prompt) or fails (e.g. base branch sync), GitLane returns to the original branch and restores the auto-stash there. When restoring onto the new task branch is declined, the stash name is shown.
- `② 작업 반영` and `③ 운영 반영` return to the original branch when an unexpected error occurs (skipped while a merge is in progress or the working tree is dirty).
- Network git commands (`fetch`, `pull`, `push`, remote branch deletion) time out after 120 seconds with a clear message instead of hanging.
- All git commands run with `GIT_OPTIONAL_LOCKS=0`, so background status refreshes no longer contend with your own git commands for `index.lock`.
- Running a second GitLane workflow on the same repository while one is in progress is now blocked.
- Repository config: invalid `separator` values (whitespace, Git ref forbidden characters, longer than 2 characters) fall back to `_` with a warning, and files saved with a UTF-8 BOM are loaded correctly.
- Repository config is stored in `.git/gitlane.json` instead of the working tree (`.gitlane.json` in the repository root is still read for backward compatibility).
- `① 작업 시작` lists the uncommitted files and lets you name the auto-stash (default `gitlane: auto-stash (<branch>, <YYYYMMDD>)`).

## [0.6.0] - 2026-11-24

### Added
- Base-branch selection in `① 작업 시작 (startTask)` when `useDevelopBranch: true`, allowing you to fork from `develop` (default) or `master` (production hotfix).

### Changed
- Aligned release version with GitLane IntelliJ Plugin 0.6.0 (replaced deprecated `FileEditorManager.openFile(VirtualFile, boolean)` with `OpenFileDescriptor.navigate(true)`).

## [0.5.1] - 2026-11-24

### Changed
- Aligned release version with GitLane IntelliJ Plugin 0.5.1 (offloaded IDE/Git state refresh off EDT in `InitConfigAction` and `GitLaneConfigurable`).

## [0.5.0] - 2026-11-24

### Added
- `.gitlane.json` auto-detect creation/open wizard (`GitLane: 설정 (.gitlane.json)`), detecting `develop`, `master`, or `main` to recommend 2-stage or direct-to-master mode.
- Bulk cleanup of already-merged task branches (`GitLane: 완료된 작업 브랜치 정리`) with native multi-select picker.
- Commit preview (up to 5 lines) inside `② 작업 반영` confirmation QuickPick, matching `③ 운영 반영`.
- Optional `stash pop` restore prompt right after creating or switching to a task branch during dirty-tree auto-stash in `① 작업 시작`.

### Changed
- Friendly Korean recovery guidance when `git pull --ff-only` fails due to branch divergence or when `git push` is rejected (`non-fast-forward` / `fetch first`), keeping the task branch intact on push failure.
- Added a unified bottom `도구 / 설정` section in the GitLane menu.

## [0.4.0] - 2026-11-24

### Added
- Automatic multi-repository discovery across multi-root workspaces, nested subdirectories (up to depth 2), and Git submodules/worktrees, with path-segment disambiguation for duplicate folder names.
- Unified single Status Bar item with conflict-priority indicator, active-editor tracking, and a full multi-repository hover tooltip.
- Single-screen grouped QuickPick menu (`QuickPickItemKind.Separator` per repository) showing each repository's branch state and contextual workflow actions side by side.

## [0.3.0] - 2026-11-24

### Added
- Merge target selector for task branches (`develop`, `master`, or `develop + master` in parallel) with per-target conflict continuation and automatic branch cleanup.
- Standalone `GitLane: 작업 브랜치 삭제` (`gitlane.deleteTaskBranch`) command with safe (`-d`) vs. unmerged-warning force (`-D`) deletion.
- Branch-cleanup prompt when a task branch already has 0 ahead commits against the selected target(s).

### Changed
- Task-branch merge (`gitlane.mergeToDevelop`) and deletion (`gitlane.deleteTaskBranch`) actions are now hidden in both the GitLane menu and Command Palette unless checked out on a non-protected task branch.

## [0.2.1] - 2026-11-24

### Changed
- Aligned release version with GitLane IntelliJ Plugin 0.2.1 (contextual merge-conflict action visibility).

## [0.2.0] - 2026-11-19

### Added
- `useDevelopBranch` option (both `.gitlane.json` and `gitlane.useDevelopBranch` setting, default `true`): set to `false` to fork task branches from `master` (or `main`) and merge directly back into `master` without requiring a `develop` branch.
- Dynamic quick-pick menu, conflict labels (`mergeToMaster`), and status bar tooltips tailored for direct-to-master repositories.

## [0.1.0] - 2026-11-19

### Added
- Initial marketplace release of **GitLane**.
- Core workflow commands: `startTask`, `mergeToDevelop`, `releaseToMaster`, `continueMerge`, `abortMerge`, and `openConflictManager`.
- Local-timezone `YYYYMMDD_<task>` branch naming validation and sanitization.
- IntelliJ-style Conflict Manager Webview with per-file resolution (`--ours` / `--theirs`), VS Code 3-Way Merge Editor launcher, merge completion, and merge abort guardrails.
- Status bar indicator and Source Control (`scm/title`) quick-access button.
- Repository-level `.gitlane.json` configuration support with VS Code settings fallback.
