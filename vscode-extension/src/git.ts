import { execFile } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';

export class GitError extends Error {
  readonly args: string[];
  readonly exitCode: number | null;
  readonly stdout: string;
  readonly stderr: string;

  constructor(
    message: string,
    args: string[],
    exitCode: number | null,
    stdout: string,
    stderr: string
  ) {
    super(message);
    this.name = 'GitError';
    this.args = args;
    this.exitCode = exitCode;
    this.stdout = stdout;
    this.stderr = stderr;
  }
}

export interface MergeResult {
  ok: boolean;
  conflicted: boolean;
  conflictedFiles: string[];
  output: string;
}

export interface UnmergedEntry {
  path: string;
  xy: string;
}

interface ExecResult {
  exitCode: number;
  stdout: string;
  stderr: string;
}

export interface GitClientOptions {
  /** Timeout for network commands (fetch / pull / push). Defaults to 120 seconds. */
  networkTimeoutMs?: number;
}

export const DEFAULT_NETWORK_TIMEOUT_MS = 120_000;

export class GitClient {
  private static readonly UNMERGED_STATUSES = new Set([
    'UU',
    'AA',
    'DD',
    'AU',
    'UA',
    'DU',
    'UD',
  ]);

  private readonly networkTimeoutMs: number;

  constructor(
    private readonly cwd: string,
    options: GitClientOptions = {}
  ) {
    this.networkTimeoutMs = options.networkTimeoutMs ?? DEFAULT_NETWORK_TIMEOUT_MS;
  }

  private runRaw(args: string[], timeoutMs = 0): Promise<ExecResult> {
    return new Promise((resolve, reject) => {
      execFile(
        'git',
        args,
        {
          cwd: this.cwd,
          env: {
            ...process.env,
            GIT_TERMINAL_PROMPT: '0',
            // Read-only commands (status/diff) must not take the index lock opportunistically,
            // otherwise background status refreshes can collide with the user's own git commands.
            GIT_OPTIONAL_LOCKS: '0',
          },
          maxBuffer: 10 * 1024 * 1024,
          timeout: timeoutMs,
        },
        (error, stdout, stderr) => {
          if (!error) {
            resolve({ exitCode: 0, stdout, stderr });
            return;
          }

          const nodeErr = error as NodeJS.ErrnoException & {
            code?: number | string;
            killed?: boolean;
          };
          if (timeoutMs > 0 && nodeErr.killed) {
            reject(
              new GitError(
                `원격 작업(git ${args.join(' ')})이 ${Math.round(timeoutMs / 1000)}초 안에 끝나지 않아 중단했습니다. 네트워크 연결이나 인증(SSH 키·자격 증명) 상태를 확인해 주세요.`,
                args,
                null,
                stdout,
                stderr
              )
            );
            return;
          }
          if (typeof nodeErr.code === 'number') {
            resolve({ exitCode: nodeErr.code, stdout, stderr });
            return;
          }

          // Spawn error (e.g., git binary missing or ENOENT cwd)
          reject(
            new GitError(
              `git 명령 실행에 실패했습니다: ${nodeErr.message}`,
              args,
              null,
              stdout,
              stderr
            )
          );
        }
      );
    });
  }

  private async runOrThrow(args: string[], timeoutMs = 0): Promise<ExecResult> {
    const res = await this.runRaw(args, timeoutMs);
    if (res.exitCode !== 0) {
      const detail = (res.stderr || res.stdout).trim() || `exit code ${res.exitCode}`;
      throw new GitError(
        `git ${args.join(' ')} 실패: ${detail}`,
        args,
        res.exitCode,
        res.stdout,
        res.stderr
      );
    }
    return res;
  }

  async getRepoRoot(): Promise<string> {
    const res = await this.runOrThrow(['rev-parse', '--show-toplevel']);
    return res.stdout.trim();
  }

  async getGitDir(): Promise<string> {
    const res = await this.runOrThrow(['rev-parse', '--git-dir']);
    return path.resolve(this.cwd, res.stdout.trim());
  }

  /**
   * Returns current branch name, or null when HEAD is detached.
   */
  async getCurrentBranch(): Promise<string | null> {
    const res = await this.runRaw(['symbolic-ref', '--quiet', '--short', 'HEAD']);
    if (res.exitCode === 0) {
      const branch = res.stdout.trim();
      return branch.length > 0 ? branch : null;
    }
    return null;
  }

  async listLocalBranches(): Promise<string[]> {
    const res = await this.runOrThrow(['for-each-ref', '--format=%(refname:short)', 'refs/heads/']);
    return res.stdout
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line.length > 0);
  }

  async isMergeInProgress(): Promise<boolean> {
    const res = await this.runRaw(['rev-parse', '--verify', '-q', 'MERGE_HEAD']);
    return res.exitCode === 0;
  }

  async isRebaseInProgress(): Promise<boolean> {
    const gitDir = await this.getGitDir();
    return (
      fs.existsSync(path.join(gitDir, 'rebase-merge')) ||
      fs.existsSync(path.join(gitDir, 'rebase-apply'))
    );
  }

  async getConflictedFiles(): Promise<string[]> {
    const res = await this.runOrThrow(['diff', '-z', '--name-only', '--diff-filter=U']);
    return res.stdout.split('\0').filter((line) => line.length > 0);
  }

  async getUnmergedEntries(): Promise<UnmergedEntry[]> {
    const res = await this.runOrThrow(['status', '--porcelain=v1', '-z']);
    const tokens = res.stdout.split('\0');
    const entries: UnmergedEntry[] = [];

    for (let i = 0; i < tokens.length; i++) {
      const token = tokens[i];
      if (token.length < 4) {
        continue;
      }
      const xy = token.slice(0, 2);
      const filePath = token.slice(3);
      if (xy[0] === 'R' || xy[0] === 'C' || xy[1] === 'R' || xy[1] === 'C') {
        i += 1;
      }
      if (GitClient.UNMERGED_STATUSES.has(xy) && filePath.length > 0) {
        entries.push({ path: filePath, xy });
      }
    }

    return entries;
  }

  async resolveConflictFile(filePath: string, side: 'ours' | 'theirs'): Promise<void> {
    const entries = await this.getUnmergedEntries();
    const entry = entries.find((item) => item.path === filePath);
    if (!entry) {
      throw new Error(`충돌 상태가 아닌 파일입니다: ${filePath}`);
    }

    const deletedOrAbsentOnChosenSide =
      (side === 'ours' && (entry.xy === 'DU' || entry.xy === 'DD' || entry.xy === 'UA')) ||
      (side === 'theirs' && (entry.xy === 'UD' || entry.xy === 'DD' || entry.xy === 'AU'));

    if (deletedOrAbsentOnChosenSide) {
      await this.runOrThrow(['rm', '-f', '--', filePath]);
      return;
    }

    await this.runOrThrow(['checkout', `--${side}`, '--', filePath]);
    await this.runOrThrow(['add', '--', filePath]);
  }

  async getUncommittedChanges(): Promise<string[]> {
    const res = await this.runOrThrow(['status', '--porcelain=v1', '-z']);
    if (res.stdout.length === 0) {
      return [];
    }
    const tokens = res.stdout.split('\0');
    const changes: string[] = [];
    for (let i = 0; i < tokens.length; i++) {
      const token = tokens[i];
      if (token.length < 4) {
        continue;
      }
      const xy = token.slice(0, 2);
      const filePath = token.slice(3);
      let displayPath = filePath;
      if (xy[0] === 'R' || xy[0] === 'C' || xy[1] === 'R' || xy[1] === 'C') {
        const origPath = tokens[i + 1] ?? '';
        i += 1;
        if (origPath.length > 0) {
          displayPath = `${origPath} -> ${filePath}`;
        }
      }
      let label = '[수정]';
      if (xy === '??') {
        label = '[미추적]';
      } else if (xy.includes('U') || xy === 'AA' || xy === 'DD') {
        label = '[충돌]';
      } else if (xy.includes('A')) {
        label = '[추가]';
      } else if (xy.includes('D')) {
        label = '[삭제]';
      } else if (xy.includes('R')) {
        label = '[이름변경]';
      } else if (xy.includes('C')) {
        label = '[복사]';
      }
      changes.push(`${label} ${displayPath}`);
    }
    return changes;
  }

  async hasUncommittedChanges(): Promise<boolean> {
    return (await this.getUncommittedChanges()).length > 0;
  }

  async hasRemote(remote: string): Promise<boolean> {
    const res = await this.runRaw(['remote', 'get-url', remote]);
    return res.exitCode === 0;
  }

  async branchExistsLocal(branch: string): Promise<boolean> {
    const res = await this.runRaw(['show-ref', '--verify', '--quiet', `refs/heads/${branch}`]);
    return res.exitCode === 0;
  }

  async branchExistsRemote(remote: string, branch: string): Promise<boolean> {
    const res = await this.runRaw([
      'show-ref',
      '--verify',
      '--quiet',
      `refs/remotes/${remote}/${branch}`,
    ]);
    return res.exitCode === 0;
  }

  async fetch(remote: string): Promise<void> {
    await this.runOrThrow(['fetch', remote, '--prune'], this.networkTimeoutMs);
  }

  /**
   * Ensures a local branch exists, creating a tracking branch from remote if missing locally.
   */
  async ensureLocalBranch(branch: string, remote: string): Promise<boolean> {
    if (await this.branchExistsLocal(branch)) {
      return true;
    }
    if ((await this.hasRemote(remote)) && (await this.branchExistsRemote(remote, branch))) {
      await this.runOrThrow(['branch', '--track', branch, `${remote}/${branch}`]);
      return true;
    }
    return false;
  }

  async checkout(branch: string): Promise<void> {
    await this.runOrThrow(['checkout', branch]);
  }

  async checkoutNewBranch(branch: string): Promise<void> {
    await this.runOrThrow(['checkout', '-b', branch]);
  }

  async pullFastForwardOnly(remote: string, branch: string): Promise<void> {
    await this.runOrThrow(['pull', '--ff-only', remote, branch], this.networkTimeoutMs);
  }

  async getStashHeadOid(): Promise<string | null> {
    const res = await this.runRaw(['rev-parse', '--verify', '-q', 'refs/stash']);
    if (res.exitCode !== 0) {
      return null;
    }
    const oid = res.stdout.trim();
    return oid.length > 0 ? oid : null;
  }

  /**
   * Stashes tracked + untracked changes. Returns the new stash commit id, or null when nothing was stashed.
   */
  async stashPush(message: string): Promise<string | null> {
    const before = await this.getStashHeadOid();
    await this.runOrThrow(['stash', 'push', '-u', '-m', message]);
    const after = await this.getStashHeadOid();
    return after !== null && after !== before ? after : null;
  }

  async stashPop(): Promise<void> {
    await this.runOrThrow(['stash', 'pop']);
  }

  async merge(branch: string, noFastForward: boolean): Promise<MergeResult> {
    const args = ['merge', ...(noFastForward ? ['--no-ff'] : []), '--no-edit', branch];
    const res = await this.runRaw(args);
    const output = `${res.stdout}\n${res.stderr}`.trim();

    if (res.exitCode === 0) {
      return {
        ok: true,
        conflicted: false,
        conflictedFiles: [],
        output,
      };
    }

    const [merging, conflictedFiles] = await Promise.all([
      this.isMergeInProgress(),
      this.getConflictedFiles(),
    ]);

    if (merging || conflictedFiles.length > 0) {
      return {
        ok: false,
        conflicted: true,
        conflictedFiles,
        output,
      };
    }

    throw new GitError(
      `git ${args.join(' ')} 실패: ${output || `exit code ${res.exitCode}`}`,
      args,
      res.exitCode,
      res.stdout,
      res.stderr
    );
  }

  async mergeAbort(): Promise<void> {
    await this.runOrThrow(['merge', '--abort']);
  }

  async commitMerge(): Promise<void> {
    await this.runOrThrow(['commit', '--no-edit']);
  }

  async push(remote: string, branch: string): Promise<void> {
    await this.runOrThrow(['push', '-u', remote, branch], this.networkTimeoutMs);
  }

  async deleteLocalBranch(branch: string, force = false): Promise<void> {
    await this.runOrThrow(['branch', force ? '-D' : '-d', branch]);
  }

  async deleteRemoteBranch(remote: string, branch: string): Promise<void> {
    await this.runOrThrow(['push', remote, '--delete', branch], this.networkTimeoutMs);
  }

  async getAheadCommits(base: string, head: string): Promise<string[]> {
    const res = await this.runOrThrow(['log', '--oneline', `${base}..${head}`]);
    return res.stdout
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line.length > 0);
  }

  /**
   * Returns true when `branch` (already contained in `base`) sits on the first-parent chain of `base`,
   * i.e. the branch has no commits of its own (freshly created, or fast-forward merged).
   * A branch merged with a merge commit (`--no-ff`) is reached only through a second parent and returns false.
   */
  async isOnFirstParentChain(base: string, branch: string): Promise<boolean> {
    const chain = await this.runOrThrow(['rev-list', '--first-parent', base, `^${branch}`]);
    const commits = chain.stdout
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line.length > 0);
    if (commits.length === 0) {
      return true;
    }
    const oldest = commits[commits.length - 1];
    const [parentRes, branchRes] = await Promise.all([
      this.runRaw(['rev-parse', '--verify', '-q', `${oldest}^1`]),
      this.runRaw(['rev-parse', '--verify', '-q', `${branch}^{commit}`]),
    ]);
    if (parentRes.exitCode !== 0 || branchRes.exitCode !== 0) {
      return false;
    }
    return parentRes.stdout.trim() === branchRes.stdout.trim();
  }
}
