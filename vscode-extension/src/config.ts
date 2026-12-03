import * as fs from 'node:fs';
import * as path from 'node:path';

export interface FlowConfig {
  useDevelopBranch: boolean;
  developBranch: string;
  masterBranch: string;
  remote: string;
  dateFormat: 'YYYYMMDD';
  separator: string;
  returnToDevelopAfterRelease: boolean;
  useNoFastForwardMerge: boolean;
}

export const CONFIG_FILENAME = '.gitlane.json';
export const LOCAL_CONFIG_FILENAME = 'gitlane.json';

export const DEFAULT_FLOW_CONFIG: FlowConfig = {
  useDevelopBranch: true,
  developBranch: 'develop',
  masterBranch: 'master',
  remote: 'origin',
  dateFormat: 'YYYYMMDD',
  separator: '_',
  returnToDevelopAfterRelease: true,
  useNoFastForwardMerge: true,
};

export interface LoadedConfigResult {
  config: FlowConfig;
  warning?: string;
}

export function getTaskBaseBranch(
  config: Pick<FlowConfig, 'useDevelopBranch' | 'developBranch' | 'masterBranch'>
): string {
  return config.useDevelopBranch ? config.developBranch : config.masterBranch;
}

function pickNonEmptyString(value: unknown): string | undefined {
  if (typeof value === 'string') {
    const trimmed = value.trim();
    if (trimmed.length > 0) {
      return trimmed;
    }
  }
  return undefined;
}

const MAX_SEPARATOR_LENGTH = 2;

/**
 * A separator is embedded into the branch name, so it must itself be safe inside a Git ref.
 */
export function isValidSeparator(separator: string): boolean {
  if (separator.length === 0 || separator.length > MAX_SEPARATOR_LENGTH) {
    return false;
  }
  for (let i = 0; i < separator.length; i++) {
    const code = separator.charCodeAt(i);
    if (code < 32 || code === 127) {
      return false;
    }
  }
  if (/\s/.test(separator) || /[/~^:?*[\\]/.test(separator)) {
    return false;
  }
  return !separator.includes('..') && !separator.includes('@{');
}

function mergePartialConfig(
  base: FlowConfig,
  overrides: Partial<Record<keyof FlowConfig, unknown>>,
  warnings: string[] = [],
  sourceName = 'IDE 설정'
): FlowConfig {
  const rawSeparator = pickNonEmptyString(overrides.separator);
  let separator = base.separator;
  if (rawSeparator !== undefined) {
    if (isValidSeparator(rawSeparator)) {
      separator = rawSeparator;
    } else {
      warnings.push(
        `${sourceName}의 separator 값('${rawSeparator}')은 브랜치 이름에 사용할 수 없어 '${base.separator}'를 사용합니다. (최대 ${MAX_SEPARATOR_LENGTH}자, 공백 및 / ~ ^ : ? * [ \\ .. 사용 불가)`
      );
    }
  }

  return {
    useDevelopBranch:
      typeof overrides.useDevelopBranch === 'boolean'
        ? overrides.useDevelopBranch
        : base.useDevelopBranch,
    developBranch: pickNonEmptyString(overrides.developBranch) ?? base.developBranch,
    masterBranch: pickNonEmptyString(overrides.masterBranch) ?? base.masterBranch,
    remote: pickNonEmptyString(overrides.remote) ?? base.remote,
    dateFormat: overrides.dateFormat === 'YYYYMMDD' ? 'YYYYMMDD' : base.dateFormat,
    separator,
    returnToDevelopAfterRelease:
      typeof overrides.returnToDevelopAfterRelease === 'boolean'
        ? overrides.returnToDevelopAfterRelease
        : base.returnToDevelopAfterRelease,
    useNoFastForwardMerge:
      typeof overrides.useNoFastForwardMerge === 'boolean'
        ? overrides.useNoFastForwardMerge
        : base.useNoFastForwardMerge,
  };
}

export function resolveGitCommonDir(repoRoot: string): string | undefined {
  try {
    const dotGit = path.join(repoRoot, '.git');
    if (!fs.existsSync(dotGit)) {
      return undefined;
    }
    const stat = fs.statSync(dotGit);
    if (stat.isDirectory()) {
      return dotGit;
    }
    if (stat.isFile()) {
      const content = fs.readFileSync(dotGit, 'utf8');
      const gitDirLine = content
        .split(/\r?\n/)
        .find((line) => line.trim().toLowerCase().startsWith('gitdir:'));
      if (!gitDirLine) {
        return undefined;
      }
      const rawGitDir = gitDirLine.slice(gitDirLine.indexOf(':') + 1).trim();
      if (!rawGitDir) {
        return undefined;
      }
      const gitDir = path.resolve(repoRoot, rawGitDir);
      const commonDirFile = path.join(gitDir, 'commondir');
      if (fs.existsSync(commonDirFile) && fs.statSync(commonDirFile).isFile()) {
        const rawCommonDir = fs.readFileSync(commonDirFile, 'utf8').trim();
        if (rawCommonDir) {
          const commonDir = path.resolve(gitDir, rawCommonDir);
          if (fs.existsSync(commonDir) && fs.statSync(commonDir).isDirectory()) {
            return commonDir;
          }
        }
      }
      if (fs.existsSync(gitDir) && fs.statSync(gitDir).isDirectory()) {
        return gitDir;
      }
    }
    return undefined;
  } catch {
    return undefined;
  }
}

export function resolveRepoConfigWritePath(repoRoot: string): string {
  const gitDir = resolveGitCommonDir(repoRoot);
  return gitDir ? path.join(gitDir, LOCAL_CONFIG_FILENAME) : path.join(repoRoot, CONFIG_FILENAME);
}

export function resolveRepoConfigReadPath(repoRoot: string): string | undefined {
  const gitDir = resolveGitCommonDir(repoRoot);
  if (gitDir) {
    const localPath = path.join(gitDir, LOCAL_CONFIG_FILENAME);
    if (fs.existsSync(localPath) && fs.statSync(localPath).isFile()) {
      return localPath;
    }
  }
  const legacyPath = path.join(repoRoot, CONFIG_FILENAME);
  if (fs.existsSync(legacyPath) && fs.statSync(legacyPath).isFile()) {
    return legacyPath;
  }
  return undefined;
}

/**
 * Loads repository configuration from `.git/gitlane.json` (or legacy `.gitlane.json`),
 * falling back to IDE overrides and built-in defaults.
 */
export function loadRepoConfig(
  repoRoot: string,
  ideOverrides?: Partial<FlowConfig>
): LoadedConfigResult {
  const warnings: string[] = [];
  const withIde = ideOverrides
    ? mergePartialConfig(DEFAULT_FLOW_CONFIG, ideOverrides, warnings)
    : { ...DEFAULT_FLOW_CONFIG };
  const withWarnings = (config: FlowConfig, extra?: string): LoadedConfigResult => {
    const all = extra ? [...warnings, extra] : warnings;
    return all.length > 0 ? { config, warning: all.join('\n') } : { config };
  };

  const configPath = resolveRepoConfigReadPath(repoRoot);
  if (!configPath) {
    return withWarnings(withIde);
  }

  const displayName =
    path.basename(configPath) === LOCAL_CONFIG_FILENAME ? `.git/${LOCAL_CONFIG_FILENAME}` : CONFIG_FILENAME;

  try {
    // Editors on Windows often save JSON with a UTF-8 BOM, which JSON.parse rejects.
    const raw = fs.readFileSync(configPath, 'utf8').replace(/^﻿/, '');
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return withWarnings(
        withIde,
        `${displayName} 형식이 올바른 JSON 객체가 아닙니다. 기본 설정을 사용합니다.`
      );
    }

    return withWarnings(
      mergePartialConfig(
        withIde,
        parsed as Partial<Record<keyof FlowConfig, unknown>>,
        warnings,
        displayName
      )
    );
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    return withWarnings(
      withIde,
      `${displayName} 파일을 읽는 중 오류가 발생했습니다 (${message}). 기본 설정을 사용합니다.`
    );
  }
}
