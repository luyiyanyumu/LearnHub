import { randomUUID } from 'node:crypto';
import { lstat, readFile } from 'node:fs/promises';
import { request as httpRequest } from 'node:http';
import { request as httpsRequest } from 'node:https';
import { basename, dirname, join } from 'node:path';
import { Readable } from 'node:stream';
import { setTimeout as delay } from 'node:timers/promises';
import {
  allowedSourcePath, gitOptions, handleSourcePatch, listSourceFiles, openSourceRepository,
  readSourceFile, sourceExec, sourceGit, sourceGitEnv, sourceHead, sourceProcessEnv, trustedExecutable,
} from './source.mjs';

const MAX_RESPONSE_BYTES = 3 * 1024 * 1024;
const MAX_TERMINAL_BYTES = 24 * 1024;
const WORKER_OPTIONS = new Set(['--repo', '--base-url', '--token-file']);
const TERMINAL_OPERATIONS = new Set(['status', 'diff', 'version']);
const HOST_WINDOWS = process.platform === 'win32';

export function workerOrigin(raw) {
  let parsed;
  try { parsed = new URL(raw); } catch { throw new Error('需要有效的本机 LearnHub 地址。'); }
  if (!['http:', 'https:'].includes(parsed.protocol) || !['localhost', '127.0.0.1', '[::1]'].includes(parsed.hostname)
      || parsed.username || parsed.password || parsed.pathname !== '/' || parsed.search || parsed.hash) {
    throw new Error('源码工作副本只连接本机 LearnHub 服务。');
  }
  if (parsed.hostname === 'localhost') parsed.hostname = '127.0.0.1';
  return parsed.origin;
}

function workerArgs(argv) {
  const values = new Map();
  for (let index = 0; index < argv.length; index += 2) {
    const [key, value] = argv.slice(index, index + 2);
    if (!WORKER_OPTIONS.has(key) || values.has(key) || !value || value.startsWith('--')) {
      throw new Error('用法：learnhub source worker --repo <独立工作副本> --base-url <本机地址> --token-file <令牌文件>');
    }
    values.set(key, value);
  }
  if (!values.has('--repo') || !values.has('--base-url')) throw new Error('源码连接需要 --repo 与 --base-url。');
  return { repo: values.get('--repo'), origin: workerOrigin(values.get('--base-url')), tokenFile: values.get('--token-file') };
}

async function workerToken(path) {
  let token = process.env.LEARNHUB_SOURCE_TOKEN;
  if (path) {
    const stat = await lstat(path);
    if (!stat.isFile() || stat.isSymbolicLink() || stat.size > 1024) throw new Error('令牌须放在本机普通文件中。');
    token = await readFile(path, 'utf8');
  }
  token = token?.trim();
  if (!token || !/^[A-Za-z0-9_-]{32,256}$/.test(token)) throw new Error('缺少有效的源码连接令牌。');
  return token;
}

function directRequest(url, { method, headers, body, signal }) {
  const send = url.startsWith('https:') ? httpsRequest : httpRequest;
  return new Promise((resolve, reject) => {
    // A fresh native socket keeps the bearer credential on the bound loopback origin.
    const request = send(url, { agent: false, method, headers, signal }, response => {
      const status = response.statusCode;
      try {
        const stream = [204, 205, 304].includes(status) ? null : Readable.toWeb(response);
        if (!stream) response.resume();
        resolve(new Response(stream, { status }));
      } catch (error) {
        response.destroy();
        reject(error);
      }
    });
    request.once('error', reject);
    request.end(body);
  });
}

function requests(origin, token, fetchImpl, signal) {
  return async (action, body) => {
    const response = await fetchImpl(origin + '/api/source-workspace/worker/' + action, {
      method: 'POST',
      redirect: 'error',
      headers: { authorization: 'Bearer ' + token, 'content-type': 'application/json' },
      body: JSON.stringify(body),
      signal: AbortSignal.any([signal, AbortSignal.timeout(8000)]),
    });
    if (response.status === 401 || response.status === 403) {
      await response.body?.cancel();
      const error = new Error('源码连接令牌校验失败。');
      error.permanent = true;
      throw error;
    }
    if (!response.ok || !response.body) {
      await response.body?.cancel();
      throw new Error('LearnHub 源码连接暂不可用。');
    }
    const reader = response.body.getReader();
    const chunks = [];
    let bytes = 0;
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        bytes += value.length;
        if (bytes > MAX_RESPONSE_BYTES) throw new Error('源码连接响应过大。');
        chunks.push(value);
      }
    } finally {
      await reader.cancel().catch(() => {});
    }
    const reply = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if (reply.code !== 200) throw new Error('LearnHub 拒绝了源码连接请求。');
    return reply.data;
  };
}

async function shellCandidates(repository) {
  const gitDirectory = dirname(repository.git);
  const gitRoot = dirname(gitDirectory);
  const fromGit = HOST_WINDOWS ? [join(gitRoot, 'bin', 'bash.exe'), join(gitRoot, 'usr', 'bin', 'bash.exe')] : [];
  const system = process.env.SystemRoot;
  const fromSystem = directory => HOST_WINDOWS && system && /^[A-Za-z]:[\\/]/.test(system) ? [join(system, directory)] : [];
  const names = [
    ['bash', HOST_WINDOWS ? ['bash.exe'] : ['bash'], fromGit],
    ['powershell', HOST_WINDOWS ? ['pwsh.exe', 'powershell.exe'] : ['pwsh'], fromSystem('System32/WindowsPowerShell/v1.0/powershell.exe')],
    ['cmd', HOST_WINDOWS ? ['cmd.exe'] : [], fromSystem('System32/cmd.exe')],
  ];
  const shells = new Map();
  for (const [name, candidates, preferred] of names) {
    const executable = await trustedExecutable(repository.root, candidates, preferred);
    if (!executable) continue;
    try {
      const output = await runShell(repository, name, executable, ['--version']);
      if (/^git version /m.test(output)) shells.set(name, executable);
    } catch { /* A shell alias or inaccessible installation is not available. */ }
  }
  return shells;
}

async function runShell(repository, shell, executable, args) {
  const env = args[0] === '--version' ? sourceProcessEnv() : await sourceGitEnv(repository);
  env.LEARNHUB_SOURCE_GIT = HOST_WINDOWS && shell === 'bash' ? repository.git.replaceAll('\\', '/') : repository.git;
  const flags = [...gitOptions, ...repository.gitTextOptions, ...args];
  if (shell === 'bash') {
    const command = 'exec "$LEARNHUB_SOURCE_GIT" ' + flags.map(value => "'" + value + "'").join(' ');
    return sourceExec(executable, ['--noprofile', '--norc', '-c', command], { cwd: repository.root, env });
  }
  if (shell === 'powershell') {
    const command = '[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); & $env:LEARNHUB_SOURCE_GIT '
      + flags.map(value => "'" + value + "'").join(' ') + '; exit $LASTEXITCODE';
    return sourceExec(executable, ['-NoLogo', '-NoProfile', '-NonInteractive', '-Command', command], { cwd: repository.root, env });
  }
  const command = '"chcp 65001 >nul & "%LEARNHUB_SOURCE_GIT%" ' + flags.map(value => '"' + value + '"').join(' ') + '"';
  return sourceExec(executable, ['/d', '/q', '/v:off', '/s', '/c', command],
    { cwd: repository.root, env, windowsVerbatimArguments: true });
}

async function terminalPaths(repository) {
  const status = await sourceGit(repository, ['diff', '--no-ext-diff', '--no-textconv', '--ignore-submodules=all', '--name-only', '--diff-filter=ACDMRTUXB', '-z', 'HEAD', '--']);
  const paths = [];
  let length = 0;
  let truncated = false;
  for (const path of status.split('\0').filter(allowedSourcePath)) {
    length += path.length + 3;
    if (paths.length === 100 || length > 5000) {
      truncated = true;
      break;
    }
    paths.push(path);
  }
  return { paths, truncated };
}

async function runTerminal(repository, shells, { shell, operation }) {
  const executable = shells.get(shell);
  if (!TERMINAL_OPERATIONS.has(operation) || !executable) throw new Error('终端或检查项目不可用。');
  let args = ['--version'];
  let truncated = false;
  if (operation !== 'version') {
    const selection = await terminalPaths(repository);
    truncated = selection.truncated;
    if (!selection.paths.length) return { ok: true, shell, operation, output: '', truncated, head: await sourceHead(repository) };
    args = operation === 'status'
      ? ['status', '--short', '--ignore-submodules=all', '--untracked-files=no', '--', ...selection.paths]
      : ['diff', '--no-ext-diff', '--no-textconv', '--ignore-submodules=all', 'HEAD', '--', ...selection.paths];
  }
  const raw = Buffer.from(await runShell(repository, shell, executable, args));
  const output = raw.subarray(0, MAX_TERMINAL_BYTES).toString('utf8').replace(/\uFFFD$/, '');
  return { ok: true, shell, operation, output, truncated: truncated || raw.length > MAX_TERMINAL_BYTES, head: await sourceHead(repository) };
}

export async function dispatchSourceJob(repository, shells, operation, payload) {
  try {
    if (!payload || typeof payload !== 'object' || Array.isArray(payload)) throw new Error('源码连接任务参数无效。');
    switch (operation) {
      case 'list': return await listSourceFiles(repository, payload);
      case 'read': return await readSourceFile(repository, payload);
      case 'check': return await handleSourcePatch(repository, payload.patch);
      case 'apply': {
        const { fingerprints, ...result } = await handleSourcePatch(repository, payload.patch,
          { apply: true, expectedHead: payload.head, expectedFingerprints: payload.fingerprints });
        return result;
      }
      case 'terminal': return await runTerminal(repository, shells, payload);
      default: throw new Error('未知的源码工作副本操作。');
    }
  } catch (error) {
    const message = typeof error.message === 'string' ? error.message.replaceAll(repository.root, '[源码工作副本]').slice(0, 400) : '';
    return { ok: false, error: message || '源码工作副本操作失败。' };
  }
}

export async function runSourceWorker(argv, { stderr = process.stderr, fetch: fetchImpl = directRequest, signal } = {}) {
  const params = workerArgs(argv);
  const repository = await openSourceRepository(params.repo, { linked: true });
  const token = await workerToken(params.tokenFile);
  const shells = await shellCandidates(repository);
  const workerId = randomUUID();
  const local = new AbortController();
  const stop = () => local.abort();
  const active = signal ? AbortSignal.any([local.signal, signal]) : local.signal;
  process.once('SIGINT', stop).once('SIGTERM', stop);
  const request = requests(params.origin, token, fetchImpl, active);
  let pending;
  try {
    stderr.write('源码工作副本连接中。\n');
    while (!active.aborted) {
      try {
        if (pending) {
          await request('complete', pending);
          pending = undefined;
        }
        const job = await request('poll', {
          workerId, head: await sourceHead(repository), workspace: basename(repository.root), shells: [...shells.keys()],
        });
        if (job?.jobId && typeof job.operation === 'string') {
          const result = await dispatchSourceJob(repository, shells, job.operation, job.payload);
          pending = { workerId, jobId: job.jobId, result };
          continue;
        }
        await delay(500, undefined, { signal: active });
      } catch (error) {
        if (active.aborted) break;
        if (error.permanent) throw error;
        // Completion can be retried after a network error without rerunning the job.
        await delay(1500, undefined, { signal: active }).catch(() => {});
      }
    }
  } finally {
    process.removeListener('SIGINT', stop);
    process.removeListener('SIGTERM', stop);
  }
}
