import * as assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { afterEach, describe, it } from 'node:test';
import { DEFAULT_FLOW_CONFIG, FlowConfig } from '../src/config';
import { GitClient } from '../src/git';
import {
  detectRecommendedConfig,
  MergeTargetChoice,
  PendingConflictContext,
  StartBaseChoice,
  WorkflowService,
  WorkflowUI,
} from '../src/workflow';

function runGit(cwd: string, args: string[]): string {
  return execFileSync('git', args, {
    cwd,
    encoding: 'utf8',
    env: { ...process.env, GIT_TERMINAL_PROMPT: '0' },
  }).trim();
}

interface TestRepoPair {
  rootDir: string;
  bareDir: string;
  workDir: string;
  peerDir: string;
}

function createRepoFixture(): TestRepoPair {
  const rootDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'gitlane-e2e-')));
  const bareDir = path.join(rootDir, 'origin.git');
  const seedDir = path.join(rootDir, 'seed');
  const workDir = path.join(rootDir, 'work');
  const peerDir = path.join(rootDir, 'peer');

  fs.mkdirSync(bareDir);
  runGit(bareDir, ['init', '--bare']);
  runGit(bareDir, ['symbolic-ref', 'HEAD', 'refs/heads/master']);

  runGit(rootDir, ['clone', bareDir, seedDir]);
  runGit(seedDir, ['config', 'user.name', 'Seed Bot']);
  runGit(seedDir, ['config', 'user.email', 'seed@example.com']);
  runGit(seedDir, ['checkout', '-b', 'master']);

  fs.writeFileSync(path.join(seedDir, 'app.txt'), 'line1\nline2\nline3\n', 'utf8');
  runGit(seedDir, ['add', 'app.txt']);
  runGit(seedDir, ['commit', '-m', 'chore: initial commit']);
  runGit(seedDir, ['push', '-u', 'origin', 'master']);

  runGit(seedDir, ['checkout', '-b', 'develop']);
  runGit(seedDir, ['push', '-u', 'origin', 'develop']);

  runGit(rootDir, ['clone', bareDir, workDir]);
  runGit(workDir, ['config', 'user.name', 'Dev User']);
  runGit(workDir, ['config', 'user.email', 'dev@example.com']);
  runGit(workDir, ['checkout', 'develop']);

  runGit(rootDir, ['clone', bareDir, peerDir]);
  runGit(peerDir, ['config', 'user.name', 'Peer User']);
  runGit(peerDir, ['config', 'user.email', 'peer@example.com']);
  runGit(peerDir, ['checkout', 'develop']);

  return { rootDir, bareDir, workDir, peerDir };
}

class MockWorkflowUI implements WorkflowUI {
  pendingConflict: PendingConflictContext | undefined;
  infos: string[] = [];
  warnings: string[] = [];
  errors: string[] = [];
  openedFiles: string[] = [];
  lastDirtyFiles: string[] = [];

  onPromptStartBaseBranch: () => StartBaseChoice = () => 'develop';
  onPromptTaskName: (datePrefix: string) => string | undefined = () => 'login_fix';
  onPromptDirtyStartStashMessage: (changedFiles: string[], defaultMessage: string) => string | undefined = (
    _changedFiles,
    defaultMessage
  ) => defaultMessage;
  onConfirmPopStash: () => boolean = () => false;
  onConfirmExistingBranch: () => 'checkout' | 'cancel' = () => 'checkout';
  onPromptMergeTarget: () => MergeTargetChoice = () => 'develop';
  onConfirmMergeToDevelop: () => 'delete' | 'keep' | 'cancel' = () => 'delete';
  onConfirmDeleteAlreadyMergedBranch: () => boolean = () => false;
  onConfirmDeleteTaskBranch: () => boolean = () => true;
  onPromptSelectBranchesToDelete: (branches: string[]) => string[] | undefined = (branches) =>
    branches;
  onConfirmReleaseToMaster: () => 'release' | 'cancel' = () => 'release';
  onConfirmAbortMerge: () => boolean = () => true;
  onPromptConflictAction: () => 'open' | 'abort' | 'later' = () => 'open';

  async promptStartBaseBranch(): Promise<StartBaseChoice> {
    return this.onPromptStartBaseBranch();
  }

  async promptTaskName(datePrefix: string): Promise<string | undefined> {
    return this.onPromptTaskName(datePrefix);
  }

  async promptDirtyStartStashMessage(
    changedFiles: string[],
    defaultMessage: string
  ): Promise<string | undefined> {
    this.lastDirtyFiles = changedFiles;
    return this.onPromptDirtyStartStashMessage(changedFiles, defaultMessage);
  }

  async confirmPopStash(): Promise<boolean> {
    return this.onConfirmPopStash();
  }

  async confirmExistingBranch(): Promise<'checkout' | 'cancel'> {
    return this.onConfirmExistingBranch();
  }

  async promptMergeTarget(): Promise<MergeTargetChoice> {
    return this.onPromptMergeTarget();
  }

  async confirmMergeToDevelop(): Promise<'delete' | 'keep' | 'cancel'> {
    return this.onConfirmMergeToDevelop();
  }

  async confirmDeleteAlreadyMergedBranch(): Promise<boolean> {
    return this.onConfirmDeleteAlreadyMergedBranch();
  }

  async confirmDeleteTaskBranch(): Promise<boolean> {
    return this.onConfirmDeleteTaskBranch();
  }

  async promptSelectBranchesToDelete(branches: string[]): Promise<string[] | undefined> {
    return this.onPromptSelectBranchesToDelete(branches);
  }

  async confirmReleaseToMaster(): Promise<'release' | 'cancel'> {
    return this.onConfirmReleaseToMaster();
  }

  async confirmAbortMerge(): Promise<boolean> {
    return this.onConfirmAbortMerge();
  }

  async promptConflictAction(): Promise<'open' | 'abort' | 'later'> {
    return this.onPromptConflictAction();
  }

  showInfo(message: string): void {
    this.infos.push(message);
  }

  showWarning(message: string): void {
    this.warnings.push(message);
  }

  showError(message: string): void {
    this.errors.push(message);
  }

  async openConflictedFiles(files: string[]): Promise<void> {
    this.openedFiles.push(...files);
  }

  getPendingConflict(): PendingConflictContext | undefined {
    return this.pendingConflict;
  }

  setPendingConflict(context: PendingConflictContext | undefined): void {
    this.pendingConflict = context;
  }
}

const FIXED_NOW = () => new Date(2026, 10, 19, 9, 30, 0);

describe('WorkflowService end-to-end git integration', () => {
  const tempRoots: string[] = [];

  afterEach(() => {
    while (tempRoots.length > 0) {
      const dir = tempRoots.pop()!;
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  function setup(configOverrides: Partial<FlowConfig> = {}) {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);
    const git = new GitClient(fixture.workDir);
    const ui = new MockWorkflowUI();
    const config: FlowConfig = { ...DEFAULT_FLOW_CONFIG, ...configOverrides };
    const service = new WorkflowService(git, ui, config, FIXED_NOW);
    return { fixture, git, ui, service, config };
  }

  it('startTask syncs remote develop and creates YYYYMMDD_작업명 branch', async () => {
    const { fixture, git, ui, service } = setup();

    // Peer pushes a new commit to origin/develop before startTask runs.
    fs.writeFileSync(path.join(fixture.peerDir, 'peer.txt'), 'remote update\n', 'utf8');
    runGit(fixture.peerDir, ['add', 'peer.txt']);
    runGit(fixture.peerDir, ['commit', '-m', 'feat: peer update on develop']);
    runGit(fixture.peerDir, ['push', 'origin', 'develop']);

    ui.onPromptTaskName = () => 'login fix';
    const res = await service.startTask();

    assert.equal(res.status, 'success');
    assert.equal(res.branch, '20261119_login_fix');
    assert.equal(await git.getCurrentBranch(), '20261119_login_fix');
    assert.equal(fs.existsSync(path.join(fixture.workDir, 'peer.txt')), true);
  });

  it('startTask handles dirty working tree stash vs cancel and custom stash name', async () => {
    const { fixture, git, ui, service } = setup();
    fs.writeFileSync(path.join(fixture.workDir, 'app.txt'), 'modified line\n', 'utf8');
    fs.writeFileSync(path.join(fixture.workDir, 'wip.txt'), 'dirty\n', 'utf8');

    ui.onPromptDirtyStartStashMessage = () => undefined;
    const cancelled = await service.startTask();
    assert.equal(cancelled.status, 'cancelled');
    assert.equal(await git.hasUncommittedChanges(), true);
    assert.ok(ui.lastDirtyFiles.includes('[수정] app.txt'));
    assert.ok(ui.lastDirtyFiles.includes('[미추적] wip.txt'));
    assert.equal(runGit(fixture.workDir, ['stash', 'list']), '');

    ui.onPromptDirtyStartStashMessage = () => 'wip: custom stash label';
    ui.onPromptTaskName = () => 'stashed_work';
    const started = await service.startTask();
    assert.equal(started.status, 'success');
    assert.equal(await git.getCurrentBranch(), '20261119_stashed_work');
    assert.equal(await git.hasUncommittedChanges(), false);
    assert.ok(runGit(fixture.workDir, ['stash', 'list']).includes('wip: custom stash label'));
  });

  it('mergeToDevelop (delete mode) merges with --no-ff, pushes origin/develop, and deletes task branch', async () => {
    const { fixture, git, ui, service } = setup();
    ui.onPromptTaskName = () => 'feat_delete';
    await service.startTask();

    fs.writeFileSync(path.join(fixture.workDir, 'feature.txt'), 'done\n', 'utf8');
    runGit(fixture.workDir, ['add', 'feature.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: implement feature']);

    ui.onConfirmMergeToDevelop = () => 'delete';
    const res = await service.mergeToDevelop();

    assert.equal(res.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_feat_delete'), false);

    // Verify remote develop has the merge commit (--no-ff)
    runGit(fixture.peerDir, ['fetch', 'origin']);
    const remoteLog = runGit(fixture.peerDir, ['log', '--oneline', '-n', '3', 'origin/develop']);
    assert.ok(remoteLog.includes("Merge branch '20261119_feat_delete'"));
  });

  it('mergeToDevelop (keep mode) merges, pushes origin/develop, and returns to task branch', async () => {
    const { fixture, git, ui, service } = setup();
    ui.onPromptTaskName = () => 'feat_keep';
    await service.startTask();

    fs.writeFileSync(path.join(fixture.workDir, 'stage.txt'), 'v1\n', 'utf8');
    runGit(fixture.workDir, ['add', 'stage.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: stage v1']);

    ui.onConfirmMergeToDevelop = () => 'keep';
    const res = await service.mergeToDevelop();

    assert.equal(res.status, 'success');
    assert.equal(await git.getCurrentBranch(), '20261119_feat_keep');
    assert.equal(await git.branchExistsLocal('20261119_feat_keep'), true);
    runGit(fixture.peerDir, ['fetch', 'origin']);
    assert.ok(
      runGit(fixture.peerDir, ['log', '--oneline', 'origin/develop']).includes('feat: stage v1')
    );
  });

  it('mergeToDevelop blocks protected branches and dirty working trees', async () => {
    const { fixture, ui, service } = setup();

    // Currently on develop
    const onDevelop = await service.mergeToDevelop();
    assert.equal(onDevelop.status, 'blocked');

    // On master
    runGit(fixture.workDir, ['checkout', 'master']);
    const onMaster = await service.mergeToDevelop();
    assert.equal(onMaster.status, 'blocked');

    // On task branch with uncommitted change
    ui.onPromptTaskName = () => 'dirty_guard';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'dirty.txt'), 'uncommitted\n', 'utf8');
    const onDirty = await service.mergeToDevelop();
    assert.equal(onDirty.status, 'blocked');
  });

  it('releaseToMaster merges develop into master, pushes origin/master, and returns to develop', async () => {
    const { fixture, git, ui, service } = setup();
    ui.onPromptTaskName = () => 'release_item';
    await service.startTask();

    fs.writeFileSync(path.join(fixture.workDir, 'release.txt'), 'ready\n', 'utf8');
    runGit(fixture.workDir, ['add', 'release.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: ready for production']);

    ui.onConfirmMergeToDevelop = () => 'delete';
    await service.mergeToDevelop();

    ui.onConfirmReleaseToMaster = () => 'release';
    const res = await service.releaseToMaster();

    assert.equal(res.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');

    runGit(fixture.peerDir, ['fetch', 'origin']);
    const masterLog = runGit(fixture.peerDir, ['log', '--oneline', 'origin/master']);
    assert.ok(masterLog.includes("Merge branch 'develop'"));
    assert.ok(masterLog.includes('feat: ready for production'));
  });

  it('conflict flow (abort) stops cleanly and restores original task branch', async () => {
    const { fixture, git, ui, service } = setup();
    ui.onPromptTaskName = () => 'conflict_abort';
    await service.startTask();

    // Peer modifies app.txt line2 on develop and pushes
    fs.writeFileSync(path.join(fixture.peerDir, 'app.txt'), 'line1\npeer_change\nline3\n', 'utf8');
    runGit(fixture.peerDir, ['add', 'app.txt']);
    runGit(fixture.peerDir, ['commit', '-m', 'fix: peer line2']);
    runGit(fixture.peerDir, ['push', 'origin', 'develop']);

    // Local task branch modifies the same line2
    fs.writeFileSync(path.join(fixture.workDir, 'app.txt'), 'line1\nmy_change\nline3\n', 'utf8');
    runGit(fixture.workDir, ['add', 'app.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'fix: my line2']);

    ui.onConfirmMergeToDevelop = () => 'delete';
    ui.onPromptConflictAction = () => 'open';
    const mergeRes = await service.mergeToDevelop();

    assert.equal(mergeRes.status, 'conflict');
    assert.deepEqual(mergeRes.conflictedFiles, ['app.txt']);
    assert.deepEqual(ui.openedFiles, ['app.txt']);
    assert.equal(await git.isMergeInProgress(), true);
    assert.ok(ui.pendingConflict);

    ui.onConfirmAbortMerge = () => true;
    const abortRes = await service.abortMerge();
    assert.equal(abortRes.status, 'success');
    assert.equal(await git.isMergeInProgress(), false);
    assert.equal(await git.hasUncommittedChanges(), false);
    assert.equal(await git.getCurrentBranch(), '20261119_conflict_abort');
    assert.equal(ui.pendingConflict, undefined);
  });

  it('conflict flow (resolve & continue) commits, pushes origin/develop, and deletes task branch', async () => {
    const { fixture, git, ui, service } = setup();
    ui.onPromptTaskName = () => 'conflict_resolve';
    await service.startTask();

    fs.writeFileSync(path.join(fixture.peerDir, 'app.txt'), 'line1\npeer_change\nline3\n', 'utf8');
    runGit(fixture.peerDir, ['add', 'app.txt']);
    runGit(fixture.peerDir, ['commit', '-m', 'fix: peer line2']);
    runGit(fixture.peerDir, ['push', 'origin', 'develop']);

    fs.writeFileSync(path.join(fixture.workDir, 'app.txt'), 'line1\nmy_change\nline3\n', 'utf8');
    runGit(fixture.workDir, ['add', 'app.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'fix: my line2']);

    ui.onConfirmMergeToDevelop = () => 'delete';
    ui.onPromptConflictAction = () => 'open';
    const mergeRes = await service.mergeToDevelop();
    assert.equal(mergeRes.status, 'conflict');

    // Calling continue before resolving stays in conflict state
    const stillConflicted = await service.continueAfterConflict();
    assert.equal(stillConflicted.status, 'conflict');

    // User resolves conflict and stages file
    fs.writeFileSync(
      path.join(fixture.workDir, 'app.txt'),
      'line1\npeer_and_my_change\nline3\n',
      'utf8'
    );
    runGit(fixture.workDir, ['add', 'app.txt']);

    const continued = await service.continueAfterConflict();
    assert.equal(continued.status, 'success');
    assert.equal(await git.isMergeInProgress(), false);
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_conflict_resolve'), false);
    assert.equal(ui.pendingConflict, undefined);

    runGit(fixture.peerDir, ['fetch', 'origin']);
    runGit(fixture.peerDir, ['reset', '--hard', 'origin/develop']);
    assert.equal(
      fs.readFileSync(path.join(fixture.peerDir, 'app.txt'), 'utf8'),
      'line1\npeer_and_my_change\nline3\n'
    );
  });

  it('supports direct-to-master workflow without develop when useDevelopBranch is false', async () => {
    const rootDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'gitlane-direct-e2e-')));
    try {
      const bareDir = path.join(rootDir, 'origin.git');
      const seedDir = path.join(rootDir, 'seed');
      const workDir = path.join(rootDir, 'work');
      const peerDir = path.join(rootDir, 'peer');

      fs.mkdirSync(bareDir);
      runGit(bareDir, ['init', '--bare']);
      runGit(bareDir, ['symbolic-ref', 'HEAD', 'refs/heads/master']);

      runGit(rootDir, ['clone', bareDir, seedDir]);
      runGit(seedDir, ['config', 'user.name', 'Seed Bot']);
      runGit(seedDir, ['config', 'user.email', 'seed@example.com']);
      runGit(seedDir, ['checkout', '-b', 'master']);
      fs.writeFileSync(path.join(seedDir, 'app.txt'), 'base\n', 'utf8');
      runGit(seedDir, ['add', 'app.txt']);
      runGit(seedDir, ['commit', '-m', 'chore: init master']);
      runGit(seedDir, ['push', '-u', 'origin', 'master']);

      runGit(rootDir, ['clone', bareDir, workDir]);
      runGit(workDir, ['config', 'user.name', 'Dev User']);
      runGit(workDir, ['config', 'user.email', 'dev@example.com']);

      runGit(rootDir, ['clone', bareDir, peerDir]);
      runGit(peerDir, ['config', 'user.name', 'Peer User']);
      runGit(peerDir, ['config', 'user.email', 'peer@example.com']);

      const git = new GitClient(workDir);
      const ui = new MockWorkflowUI();
      const service = new WorkflowService(
        git,
        ui,
        { ...DEFAULT_FLOW_CONFIG, useDevelopBranch: false },
        FIXED_NOW
      );

      // releaseToMaster is blocked in direct mode
      const blockedRelease = await service.releaseToMaster();
      assert.equal(blockedRelease.status, 'blocked');

      // startTask forks from master
      ui.onPromptTaskName = () => 'direct_hotfix';
      const started = await service.startTask();
      assert.equal(started.status, 'success');
      assert.equal(started.branch, '20261119_direct_hotfix');
      assert.equal(await git.getCurrentBranch(), '20261119_direct_hotfix');

      // Delete mode merges straight into master and pushes origin/master
      fs.writeFileSync(path.join(workDir, 'hotfix.txt'), 'fixed\n', 'utf8');
      runGit(workDir, ['add', 'hotfix.txt']);
      runGit(workDir, ['commit', '-m', 'fix: direct hotfix']);

      ui.onConfirmMergeToDevelop = () => 'delete';
      const mergedDelete = await service.mergeToDevelop();
      assert.equal(mergedDelete.status, 'success');
      assert.equal(mergedDelete.branch, 'master');
      assert.equal(await git.getCurrentBranch(), 'master');
      assert.equal(await git.branchExistsLocal('20261119_direct_hotfix'), false);
      assert.equal(
        runGit(workDir, ['rev-parse', 'master']),
        runGit(workDir, ['rev-parse', 'origin/master'])
      );

      // Keep mode merges into master and returns to task branch
      ui.onPromptTaskName = () => 'direct_keep';
      await service.startTask();
      fs.writeFileSync(path.join(workDir, 'keep.txt'), 'keep\n', 'utf8');
      runGit(workDir, ['add', 'keep.txt']);
      runGit(workDir, ['commit', '-m', 'feat: keep branch']);

      ui.onConfirmMergeToDevelop = () => 'keep';
      const mergedKeep = await service.mergeToDevelop();
      assert.equal(mergedKeep.status, 'success');
      assert.equal(mergedKeep.branch, '20261119_direct_keep');
      assert.equal(await git.getCurrentBranch(), '20261119_direct_keep');
      assert.equal(await git.branchExistsLocal('20261119_direct_keep'), true);
    } finally {
      fs.rmSync(rootDir, { recursive: true, force: true });
    }
  });

  it('supports master-only and both (develop + master) merge targets including conflict continuation and already-merged cleanup', async () => {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);

    const git = new GitClient(fixture.workDir);
    const ui = new MockWorkflowUI();
    const service = new WorkflowService(git, ui, DEFAULT_FLOW_CONFIG, FIXED_NOW);

    // 1) Task -> master directly (even when develop mode is enabled), delete branch, return to develop
    ui.onPromptTaskName = () => 'hotfix_master_only';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'master_only.txt'), 'hotfix\n', 'utf8');
    runGit(fixture.workDir, ['add', 'master_only.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'fix: master only']);

    ui.onPromptMergeTarget = () => 'master';
    ui.onConfirmMergeToDevelop = () => 'delete';
    const masterOnly = await service.mergeToDevelop();
    assert.equal(masterOnly.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_hotfix_master_only'), false);
    // master received it while develop did NOT receive hotfix_master_only directly
    runGit(fixture.peerDir, ['fetch', 'origin']);
    assert.equal(
      runGit(fixture.peerDir, ['rev-parse', 'origin/master']),
      runGit(fixture.workDir, ['rev-parse', 'master'])
    );

    // 2) Task -> both (develop + master) cleanly, delete branch
    ui.onPromptTaskName = () => 'sync_both_clean';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'both.txt'), 'both\n', 'utf8');
    runGit(fixture.workDir, ['add', 'both.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: both branches']);

    ui.onPromptMergeTarget = () => 'both';
    ui.onConfirmMergeToDevelop = () => 'delete';
    const bothClean = await service.mergeToDevelop();
    assert.equal(bothClean.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_sync_both_clean'), false);
    runGit(fixture.peerDir, ['fetch', 'origin']);
    assert.equal(
      runGit(fixture.workDir, ['rev-parse', 'develop']),
      runGit(fixture.peerDir, ['rev-parse', 'origin/develop'])
    );
    assert.equal(
      runGit(fixture.workDir, ['rev-parse', 'master']),
      runGit(fixture.peerDir, ['rev-parse', 'origin/master'])
    );

    // 3) Task -> both where develop conflicts first, then continueAfterConflict finishes master + deletes branch
    ui.onPromptTaskName = () => 'sync_both_conflict';
    ui.onPromptConflictAction = () => 'later';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'app.txt'), 'line1\nfrom_task_both\nline3\n', 'utf8');
    runGit(fixture.workDir, ['add', 'app.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'fix: task both edit']);

    runGit(fixture.peerDir, ['checkout', 'develop']);
    runGit(fixture.peerDir, ['pull', '--ff-only', 'origin', 'develop']);
    fs.writeFileSync(path.join(fixture.peerDir, 'app.txt'), 'line1\nfrom_peer_dev\nline3\n', 'utf8');
    runGit(fixture.peerDir, ['add', 'app.txt']);
    runGit(fixture.peerDir, ['commit', '-m', 'fix: peer dev edit']);
    runGit(fixture.peerDir, ['push', 'origin', 'develop']);

    const conflicted = await service.mergeToDevelop();
    assert.equal(conflicted.status, 'conflict');
    assert.equal(ui.pendingConflict?.targetBranch, 'develop');
    assert.deepEqual(ui.pendingConflict?.remainingTargets, ['master']);

    fs.writeFileSync(path.join(fixture.workDir, 'app.txt'), 'line1\nresolved_both\nline3\n', 'utf8');
    runGit(fixture.workDir, ['add', 'app.txt']);

    const resumed = await service.continueAfterConflict();
    assert.equal(resumed.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_sync_both_conflict'), false);
    assert.equal(ui.pendingConflict, undefined);
    runGit(fixture.peerDir, ['fetch', 'origin']);
    runGit(fixture.peerDir, ['checkout', 'master']);
    runGit(fixture.peerDir, ['reset', '--hard', 'origin/master']);
    assert.equal(
      fs.readFileSync(path.join(fixture.peerDir, 'app.txt'), 'utf8'),
      'line1\nfrom_task_both\nline3\n'
    );

    // 4) Task kept after merge -> next call offers already-merged branch cleanup
    ui.onPromptTaskName = () => 'already_merged_cleanup';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'cleanup.txt'), 'cleanup\n', 'utf8');
    runGit(fixture.workDir, ['add', 'cleanup.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: cleanup']);

    ui.onPromptMergeTarget = () => 'develop';
    ui.onConfirmMergeToDevelop = () => 'keep';
    await service.mergeToDevelop();
    assert.equal(await git.getCurrentBranch(), '20261119_already_merged_cleanup');

    ui.onConfirmDeleteAlreadyMergedBranch = () => true;
    const cleaned = await service.mergeToDevelop();
    assert.equal(cleaned.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_already_merged_cleanup'), false);
  });

  it('deleteTaskBranch guards protected/dirty states and handles merged (-d) vs unmerged (-D) deletion', async () => {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);

    const git = new GitClient(fixture.workDir);
    const ui = new MockWorkflowUI();
    const service = new WorkflowService(git, ui, DEFAULT_FLOW_CONFIG, FIXED_NOW);

    // Guardrail 1: protected branch cannot be deleted
    const blockedProtected = await service.deleteTaskBranch();
    assert.equal(blockedProtected.status, 'blocked');

    // Create task branch with uncommitted change -> blocked
    ui.onPromptTaskName = () => 'delete_me';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'dirty.txt'), 'dirty\n', 'utf8');
    const blockedDirty = await service.deleteTaskBranch();
    assert.equal(blockedDirty.status, 'blocked');

    // Commit -> unmerged branch: cancel when declined, then force delete when confirmed
    runGit(fixture.workDir, ['add', 'dirty.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'wip: unmerged']);

    ui.onConfirmDeleteTaskBranch = () => false;
    const cancelled = await service.deleteTaskBranch();
    assert.equal(cancelled.status, 'cancelled');
    assert.equal(await git.branchExistsLocal('20261119_delete_me'), true);

    ui.onConfirmDeleteTaskBranch = () => true;
    const deletedUnmerged = await service.deleteTaskBranch();
    assert.equal(deletedUnmerged.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_delete_me'), false);

    // Safe delete (-d) for branch already merged into develop
    ui.onPromptTaskName = () => 'merged_safe_delete';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'merged.txt'), 'merged\n', 'utf8');
    runGit(fixture.workDir, ['add', 'merged.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: merged']);

    ui.onPromptMergeTarget = () => 'develop';
    ui.onConfirmMergeToDevelop = () => 'keep';
    await service.mergeToDevelop();
    assert.equal(await git.getCurrentBranch(), '20261119_merged_safe_delete');

    const deletedMerged = await service.deleteTaskBranch();
    assert.equal(deletedMerged.status, 'success');
    assert.equal(await git.getCurrentBranch(), 'develop');
    assert.equal(await git.branchExistsLocal('20261119_merged_safe_delete'), false);
  });

  it('startTask can pop auto-stashed edits onto the newly created task branch', async () => {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);

    const git = new GitClient(fixture.workDir);
    const ui = new MockWorkflowUI();
    const service = new WorkflowService(git, ui, DEFAULT_FLOW_CONFIG, FIXED_NOW);

    fs.writeFileSync(path.join(fixture.workDir, 'app.txt'), 'dirty_to_pop\n', 'utf8');
    ui.onPromptTaskName = () => 'pop_stash_task';
    ui.onPromptDirtyStartStashMessage = (_files, defaultMessage) => defaultMessage;
    ui.onConfirmPopStash = () => true;

    const started = await service.startTask();
    assert.equal(started.status, 'success');
    assert.equal(await git.getCurrentBranch(), '20261119_pop_stash_task');
    assert.equal(
      fs.readFileSync(path.join(fixture.workDir, 'app.txt'), 'utf8'),
      'dirty_to_pop\n'
    );
  });

  it('cleanupMergedBranches deletes only merged non-current non-protected branches', async () => {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);

    const git = new GitClient(fixture.workDir);
    const ui = new MockWorkflowUI();
    const service = new WorkflowService(git, ui, DEFAULT_FLOW_CONFIG, FIXED_NOW);

    // 1. Create and merge branch A (kept)
    ui.onPromptTaskName = () => 'merged_done';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'a.txt'), 'a\n', 'utf8');
    runGit(fixture.workDir, ['add', 'a.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: a']);
    ui.onPromptMergeTarget = () => 'develop';
    ui.onConfirmMergeToDevelop = () => 'keep';
    await service.mergeToDevelop();

    // 2. Create unmerged branch B
    ui.onPromptTaskName = () => 'wip_unmerged';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'b.txt'), 'b\n', 'utf8');
    runGit(fixture.workDir, ['add', 'b.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'wip: b']);

    // Switch back to develop so currentBranch is protected
    await git.checkout('develop');

    let offeredCandidates: string[] = [];
    ui.onPromptSelectBranchesToDelete = (branches) => {
      offeredCandidates = branches;
      return branches;
    };

    const res = await service.cleanupMergedBranches();
    assert.equal(res.status, 'success');
    assert.deepEqual(offeredCandidates, ['20261119_merged_done']);
    assert.equal(await git.branchExistsLocal('20261119_merged_done'), false);
    assert.equal(await git.branchExistsLocal('20261119_wip_unmerged'), true);
    assert.equal(await git.branchExistsLocal('develop'), true);
    assert.equal(await git.branchExistsLocal('master'), true);
  });

  it('detectRecommendedConfig recommends 2-stage for develop+master and direct mode for main-only', async () => {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);
    const gitWithDevelop = new GitClient(fixture.workDir);
    const recDevelop = await detectRecommendedConfig(gitWithDevelop);
    assert.equal(recDevelop.useDevelopBranch, true);
    assert.equal(recDevelop.masterBranch, 'master');

    const mainOnlyRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'gitlane-main-')));
    tempRoots.push(mainOnlyRoot);
    runGit(mainOnlyRoot, ['init']);
    runGit(mainOnlyRoot, ['config', 'user.name', 'Test']);
    runGit(mainOnlyRoot, ['config', 'user.email', 'test@example.com']);
    runGit(mainOnlyRoot, ['checkout', '-b', 'main']);
    fs.writeFileSync(path.join(mainOnlyRoot, 'README.md'), '# hi\n', 'utf8');
    runGit(mainOnlyRoot, ['add', '.']);
    runGit(mainOnlyRoot, ['commit', '-m', 'init']);

    const gitMainOnly = new GitClient(mainOnlyRoot);
    const recMain = await detectRecommendedConfig(gitMainOnly);
    assert.equal(recMain.useDevelopBranch, false);
    assert.equal(recMain.masterBranch, 'main');
  });

  it('provides friendly Korean recovery guidance when push is rejected and keeps task branch', async () => {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);

    const git = new GitClient(fixture.workDir);
    const ui = new MockWorkflowUI();
    const service = new WorkflowService(git, ui, DEFAULT_FLOW_CONFIG, FIXED_NOW);

    // Start task from initial develop
    ui.onPromptTaskName = () => 'push_reject_case';
    await service.startTask();
    fs.writeFileSync(path.join(fixture.workDir, 'task.txt'), 'task\n', 'utf8');
    runGit(fixture.workDir, ['add', 'task.txt']);
    runGit(fixture.workDir, ['commit', '-m', 'feat: task']);

    // Peer pushes a commit to origin/develop after workDir syncs?
    // Simulate by syncing in mergeToDevelop, then having peer push right before push?
    // Instead, stub git.push to throw non-fast-forward error cleanly.
    const originalPush = git.push.bind(git);
    git.push = async () => {
      throw new Error('git push 실패: ! [rejected] develop -> develop (non-fast-forward)');
    };

    ui.onPromptMergeTarget = () => 'develop';
    ui.onConfirmMergeToDevelop = () => 'delete';

    await assert.rejects(
      () => service.mergeToDevelop(),
      (err: Error) => {
        assert.match(err.message, /푸시가 거절되었습니다/);
        assert.match(err.message, /Pull\(동기화\)/);
        return true;
      }
    );

    // Restore and verify task branch was NOT deleted
    git.push = originalPush;
    assert.equal(await git.branchExistsLocal('20261119_push_reject_case'), true);
  });

  it('startTask can fork hotfix branch from master when develop has unreleased commits and skips prompt in direct mode', async () => {
    const fixture = createRepoFixture();
    tempRoots.push(fixture.rootDir);

    // Peer adds an unreleased commit to origin/develop (not in master)
    fs.writeFileSync(path.join(fixture.peerDir, 'unreleased.txt'), 'only develop\n', 'utf8');
    runGit(fixture.peerDir, ['add', 'unreleased.txt']);
    runGit(fixture.peerDir, ['commit', '-m', 'feat: unreleased on develop']);
    runGit(fixture.peerDir, ['push', 'origin', 'develop']);

    const git = new GitClient(fixture.workDir);
    const ui = new MockWorkflowUI();
    const service = new WorkflowService(git, ui, DEFAULT_FLOW_CONFIG, FIXED_NOW);

    ui.onPromptStartBaseBranch = () => 'master';
    ui.onPromptTaskName = () => 'hotfix_from_master';

    const hotfixRes = await service.startTask();
    assert.equal(hotfixRes.status, 'success');
    assert.equal(await git.getCurrentBranch(), '20261119_hotfix_from_master');
    assert.equal(fs.existsSync(path.join(fixture.workDir, 'unreleased.txt')), false);

    // Direct mode (useDevelopBranch: false) should not call promptStartBaseBranch
    let promptCount = 0;
    ui.onPromptStartBaseBranch = () => {
      promptCount += 1;
      return 'develop';
    };
    ui.onPromptTaskName = () => 'direct_task';
    const directService = new WorkflowService(
      git,
      ui,
      { ...DEFAULT_FLOW_CONFIG, useDevelopBranch: false },
      FIXED_NOW
    );
    const directRes = await directService.startTask();
    assert.equal(directRes.status, 'success');
    assert.equal(promptCount, 0);
  });

  it('mergeToDevelop dirty block message includes detected file names', async () => {
    const { fixture, ui, service } = setup();
    ui.onPromptTaskName = () => 'dirty_merge_msg';
    assert.equal((await service.startTask()).status, 'success');

    fs.writeFileSync(path.join(fixture.workDir, 'hidden_temp.txt'), 'temp\n', 'utf8');
    const blocked = await service.mergeToDevelop();
    assert.equal(blocked.status, 'blocked');
    assert.ok(blocked.message.includes('[미추적] hidden_temp.txt'));
  });
});
