import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import { lstat, readFile, realpath } from 'node:fs/promises';
import { delimiter, isAbsolute, join, relative, resolve } from 'node:path';
import { promisify } from 'node:util';

const exec = promisify(execFile);
const utf8 = new TextDecoder('utf-8', { fatal: true });
const MAX_PATCH_BYTES = 2 * 1024 * 1024;
const MAX_SOURCE_BYTES = 2 * 1024 * 1024;
const MAX_PATCH_FILES = 80;
const MAX_EXCERPT_BYTES = 24 * 1024;
const MARKERS = ['cli/package.json', 'frontend/package.json', 'backend/pom.xml', 'deploy/docker-compose.yml'];
const REGULAR_MODES = new Set(['100644', '100755']);
const PRIVATE_DIRECTORIES = new Set([
  '.git', '.ssh', '.gnupg', '.aws', '.docker', '.kube', '.cache', '.venv',
  '__pycache__', 'node_modules', 'dist', 'target', 'coverage', 'logs', 'uploads', 'runtime', 'backups',
]);
const PRIVATE_ROOTS = new Set(['data', 'storage', 'volume', 'volumes', 'tmp', 'temp']);
const BINARY_SUFFIX = /\.(?:pdf|docx?|xlsx?|pptx?|png|ico|jpe?g|gif|webp|avif|bmp|woff2?|ttf|otf|dll|exe|so|dylib|zip|gz|bz2|xz|7z|rar|jar|class|wasm|sqlite3?|db|bin|mp[34]|wav|flac|webm)$/i;
const PRIVATE_SUFFIX = /\.(?:pem|key|p12|pfx|ppk|kdbx|jks|keystore)$/i;
const HELP = [
  'LearnHub 源码工作区',
  '',
  '  learnhub source check <补丁文件> --repo <仓库根目录>',
  '  learnhub source apply <补丁文件> --repo <仓库根目录>',
  '  learnhub source worker --repo <独立工作副本> --base-url <本机地址> --token-file <令牌文件>',
  '',
  '支持 LearnHub 仓库中的 UTF-8 源码、配置和文档。check 验证补丁，apply 重新验证后写入工作树。',
  'worker 连接本机 LearnHub，进行源码查看、Git 检查和执行已确认的补丁。',
  '',
].join('\n');

export const gitOptions = ['--no-pager', '-c', 'core.fsmonitor=false', '-c', 'core.hooksPath=/dev/null',
  '-c', 'core.attributesFile=/dev/null', '-c', 'apply.ignoreWhitespace=no'];

const inside = (root, path) => {
  const fromRoot = relative(root, path);
  return fromRoot === '' || (!fromRoot.startsWith('..') && !isAbsolute(fromRoot));
};

export async function trustedExecutable(root, names, preferred = []) {
  const searchPath = (process.env.PATH ?? '').split(delimiter).filter(isAbsolute);
  const candidates = [...preferred, ...searchPath.flatMap(path => names.map(name => join(path, name)))];
  for (const candidate of candidates) {
    if (inside(root, candidate) || /[\\/]WindowsApps[\\/]/i.test(candidate)) continue;
    try {
      const actual = await realpath(candidate);
      if (!inside(root, actual) && (await lstat(actual)).isFile()) return actual;
    } catch (error) {
      if (!['ENOENT', 'EACCES', 'ENOTDIR'].includes(error.code)) throw error;
    }
  }
  return null;
}

export function sourceProcessEnv() {
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^(?:GIT_|BASH_ENV$|ENV$|BASH_FUNC_|SHELLOPTS$|CDPATH$|LEARNHUB_SOURCE_TOKEN$)/i.test(key)));
  Object.assign(env, {
    GIT_LITERAL_PATHSPECS: '1', GIT_OPTIONAL_LOCKS: '0', GIT_TERMINAL_PROMPT: '0', LC_ALL: 'C',
    GIT_CONFIG_NOSYSTEM: '1', GIT_CONFIG_GLOBAL: '/dev/null', GIT_ATTR_NOSYSTEM: '1',
  });
  return env;
}

export async function sourceExec(executable, args, { cwd, env = sourceProcessEnv(), input, windowsVerbatimArguments = false }) {
  const child = exec(executable, args, {
    cwd, env, windowsHide: true, windowsVerbatimArguments, maxBuffer: 4 * 1024 * 1024, timeout: 15_000,
  });
  child.child.stdin.on('error', () => {});
  child.child.stdin.end(input);
  return (await child).stdout;
}

export async function sourceGitEnv(repository) {
  const env = sourceProcessEnv();
  let filters;
  try {
    filters = await sourceExec(repository.git,
      [...gitOptions, 'config', '-z', '--name-only', '--get-regexp', '^filter\.'],
      { cwd: repository.root, env });
  } catch (error) {
    if (error.code === 1) return env;
    throw new Error('无法核验工作副本的 Git 内容过滤器。');
  }

  const names = new Set();
  for (const key of filters.split('\0')) {
    const name = /^(filter\..+)\.(?:clean|smudge|process|required)$/.exec(key)?.[1];
    if (name) names.add(name);
  }
  let index = 0;
  for (const name of names) {
    for (const suffix of ['clean', 'smudge', 'process', 'required']) {
      env['GIT_CONFIG_KEY_' + index] = name + '.' + suffix;
      env['GIT_CONFIG_VALUE_' + index] = suffix === 'required' ? 'false' : '';
      index++;
    }
  }
  env.GIT_CONFIG_COUNT = String(index);
  return env;
}

export async function sourceGit(repository, args, input) {
  try {
    const possibleConversion = ['apply', 'hash-object', 'diff', 'status'].includes(args[0]);
    const env = possibleConversion ? await sourceGitEnv(repository) : sourceProcessEnv();
    return await sourceExec(repository.git, [...gitOptions, ...repository.gitTextOptions, ...args], { cwd: repository.root, env, input });
  } catch (error) {
    if (error.code === 'ENOENT') throw new Error('找不到 Git，请先安装 Git。');
    const details = error.stderr?.trim().split('\n')[0]?.slice(0, 300);
    throw new Error('Git ' + args[0] + ' 执行失败' + (details ? '：' + details : '。'));
  }
}

function invalidPatch(detail) {
  throw new Error('补丁格式或范围无效：' + detail);
}

function decodePath(field) {
  if (!field.startsWith('"')) return field;
  const body = field.slice(1, -1);
  const pieces = body.match(/[^"\\]+|\\[0-3][0-7]{2}/g) ?? [];
  if (!field.endsWith('"') || pieces.join('') !== body) invalidPatch('路径转义无效。');
  const bytes = pieces.map(piece => piece.startsWith('\\')
    ? Buffer.from([Number.parseInt(piece.slice(1), 8)]) : Buffer.from(piece));
  try { return utf8.decode(Buffer.concat(bytes)); } catch { invalidPatch('路径编码无效。'); }
}

export function allowedSourcePath(path) {
  if (typeof path !== 'string' || path.length > 512) return false;
  const pieces = path.split('/');
  const name = pieces.at(-1);
  if (pieces.some(part => !/^[\p{L}\p{M}\p{N}_. -]+$/u.test(part) || /^[ ]|[. ]$/.test(part)
      || PRIVATE_DIRECTORIES.has(part.toLowerCase())
      || /^(?:con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³])(?:\.|$)/i.test(part))) return false;
  if (PRIVATE_ROOTS.has(pieces[0].toLowerCase()) || BINARY_SUFFIX.test(name) || PRIVATE_SUFFIX.test(name)) return false;
  if (/^\.env(?:\.|$)/i.test(name)) return /\.(?:example|sample|template)$/i.test(name) || /^\.env\.(?:example|sample|template)\./i.test(name);
  return !/^(?:\.git|\.netrc|\.npmrc|\.pypirc|id_(?:rsa|ed25519|ecdsa)|credentials|secrets)(?:$|\.(?:local|txt|json|ya?ml)$)/i.test(name);
}

function fileChange(lines, from) {
  let cursor = from;
  const heading = lines[cursor++];
  const modeLine = /^(new|deleted) file mode (100644|100755)$/.exec(lines[cursor] ?? '');
  const kind = modeLine?.[1] ?? 'modify';
  if (modeLine) cursor++;
  if (kind === 'new' && modeLine[2] !== '100644') invalidPatch('新增文件须为普通非可执行文本。');
  const indexLine = lines[cursor]?.startsWith('index ') ? lines[cursor++] : '';
  const index = /^index ([a-f0-9]{4,64})\.\.([a-f0-9]{4,64})(?: (100644|100755))?$/.exec(indexLine);
  if (indexLine && (!index || /^0+$/.test(index[1]) !== (kind === 'new') || /^0+$/.test(index[2]) !== (kind === 'deleted'))) {
    invalidPatch('索引行包含无效对象。');
  }
  const oldField = /^--- (.+?)\t?$/.exec(lines[cursor++] ?? '')?.[1];
  const newField = /^\+\+\+ (.+?)\t?$/.exec(lines[cursor++] ?? '')?.[1];
  if (!oldField || !newField) invalidPatch('每个文件须包含 --- 和 +++ 标头。');
  const oldPath = decodePath(oldField);
  const newPath = decodePath(newField);
  const path = (kind === 'new' ? newPath : oldPath).slice(2);
  const fromPath = kind === 'new' ? '/dev/null' : 'a/' + path;
  const toPath = kind === 'deleted' ? '/dev/null' : 'b/' + path;
  const pathField = kind === 'new' ? newField : oldField;
  const headLeft = kind === 'new' ? pathField.replace(/^("?)[b]\//, '$1a/') : oldField;
  const headRight = kind === 'deleted' ? pathField.replace(/^("?)[a]\//, '$1b/') : newField;
  if (heading !== 'diff --git ' + headLeft + ' ' + headRight || oldPath !== fromPath || newPath !== toPath || !allowedSourcePath(path)) {
    invalidPatch('目标必须位于仓库中，且文件标头相互匹配。');
  }

  let changed = false;
  while (lines[cursor]?.startsWith('@@ ')) {
    const hunk = /^@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@(?: .*)?$/.exec(lines[cursor++]);
    if (!hunk) invalidPatch('补丁段标头无效。');
    let oldCount = Number(hunk[1] ?? 1);
    let newCount = Number(hunk[2] ?? 1);
    if (kind === 'new' && oldCount !== 0 || kind === 'deleted' && newCount !== 0) invalidPatch('新增或删除需要完整文本差异。');
    while (oldCount > 0 || newCount > 0) {
      const prefix = lines[cursor++]?.[0];
      if (![' ', '+', '-'].includes(prefix)) invalidPatch('补丁段内容无效。');
      if (prefix !== '+') oldCount--;
      if (prefix !== '-') newCount--;
      if (oldCount < 0 || newCount < 0) invalidPatch('补丁段行数不匹配。');
      changed ||= prefix !== ' ';
      if (lines[cursor] === '\\ No newline at end of file') cursor++;
    }
  }
  if (!changed) invalidPatch('每个文件须包含文本改动。');
  return { path, cursor, metadata: { kind, oldHash: index?.[1], mode: modeLine?.[2] ?? index?.[3] } };
}

function patchTargets(patch) {
  let content;
  try { content = utf8.decode(patch); } catch { invalidPatch('需要 UTF-8 文本。'); }
  if (content.includes('\0')) invalidPatch('补丁包含二进制内容。');
  const lines = content.split('\n').map(line => line.replace(/\r$/, ''));
  if (lines.at(-1) === '') lines.pop();
  const targets = new Map();
  const folded = new Set();
  for (let cursor = 0; cursor < lines.length;) {
    const change = fileChange(lines, cursor);
    cursor = change.cursor;
    const canonical = change.path.normalize('NFC').toLowerCase();
    if (folded.has(canonical)) invalidPatch('每个文件只出现一次。');
    folded.add(canonical);
    targets.set(change.path, change.metadata);
    if (targets.size > MAX_PATCH_FILES) invalidPatch('单次补丁最多可改动 80 个文件。');
  }
  if (!targets.size) invalidPatch('没有可检查的文件。');
  return targets;
}

function gitEntries(output, fromHead) {
  const entries = new Map();
  const format = fromHead ? /^(\d{6}) blob ([a-f0-9]+)\t(.+)$/ : /^(\d{6}) ([a-f0-9]+) 0\t(.+)$/;
  for (const entry of output.split('\0')) {
    const match = format.exec(entry);
    if (match && REGULAR_MODES.has(match[1])) entries.set(match[3], { mode: match[1], hash: match[2] });
  }
  return entries;
}

export async function sourceHead(repository) {
  return (await sourceGit(repository, ['rev-parse', 'HEAD'])).trimEnd();
}

async function configuredTextOption(repository, key, allowed) {
  const env = sourceProcessEnv();
  delete env.GIT_CONFIG_NOSYSTEM;
  delete env.GIT_CONFIG_GLOBAL;
  try {
    const value = (await sourceExec(repository.git, [...gitOptions, 'config', '--get', key],
      { cwd: repository.root, env })).trimEnd().toLowerCase();
    return allowed.includes(value) ? ['-c', key + '=' + value] : [];
  } catch (error) {
    if (error.code === 1) return [];
    throw new Error('无法核验工作副本的换行配置。');
  }
}

export async function openSourceRepository(repo, { linked = false } = {}) {
  const root = await realpath(resolve(repo));
  const git = await trustedExecutable(root, process.platform === 'win32' ? ['git.exe'] : ['git']);
  if (!git) throw new Error('找不到 Git，请先安装 Git。');
  const repository = { root, git, linked, gitTextOptions: [] };
  const top = await sourceGit(repository, ['rev-parse', '--show-toplevel']);
  if (await realpath(top.trimEnd()) !== root) throw new Error('--repo 必须指向 LearnHub 仓库根目录。');
  if (linked) {
    const [gitDir, commonDir] = await Promise.all([
      sourceGit(repository, ['rev-parse', '--absolute-git-dir']),
      sourceGit(repository, ['rev-parse', '--path-format=absolute', '--git-common-dir']),
    ]);
    if (await realpath(gitDir.trimEnd()) === await realpath(commonDir.trimEnd())) {
      throw new Error('源码连接需要独立的 Git 工作副本，请选择 git worktree 建立的目录。');
    }
  }
  const [head, staged] = await sourceEntries(repository, MARKERS);
  if (MARKERS.some(path => !head.has(path) || !staged.has(path))) throw new Error('目标仓库缺少已跟踪的 LearnHub 项目标记。');
  let name;
  try { name = JSON.parse(await sourceGit(repository, ['cat-file', 'blob', head.get('cli/package.json').hash])).name; }
  catch { throw new Error('无法识别目标仓库中的 LearnHub CLI 包。'); }
  if (name !== '@luyiyanyumu/learnhub') throw new Error('目标仓库不是 LearnHub 项目。');
  repository.gitTextOptions = (await Promise.all([
    configuredTextOption(repository, 'core.autocrlf', ['true', 'false', 'input']),
    configuredTextOption(repository, 'core.eol', ['lf', 'crlf', 'native']),
  ])).flat();
  return repository;
}

async function sourceEntries(repository, paths) {
  return Promise.all([
    sourceGit(repository, ['ls-tree', '-r', '-z', 'HEAD', '--', ...paths]).then(output => gitEntries(output, true)),
    sourceGit(repository, ['ls-files', '--stage', '-z', '--', ...paths]).then(output => gitEntries(output, false)),
  ]);
}

async function regularSource(repository, path, allowMissing = false) {
  if (!allowedSourcePath(path)) throw new Error('文件路径超出 LearnHub 源码范围。');
  const pieces = path.split('/');
  let current = repository.root;
  for (const piece of pieces.slice(0, -1)) {
    current = join(current, piece);
    const stat = await lstat(current).catch(error => { if (error.code !== 'ENOENT') throw error; return null; });
    if (allowMissing && !stat) return null;
    if (!stat?.isDirectory() || stat.isSymbolicLink()) throw new Error('文件上级目录不安全：' + path);
  }
  const target = join(current, pieces.at(-1));
  const stat = await lstat(target).catch(error => { if (error.code !== 'ENOENT') throw error; return null; });
  if (allowMissing && !stat) return null;
  if (!stat?.isFile() || stat.isSymbolicLink() || stat.nlink !== 1) throw new Error('必须是现有普通文件：' + path);
  if (stat.size > MAX_SOURCE_BYTES) throw new Error('源码文件超过 2 MiB：' + path);
  const bytes = await readFile(target);
  let text;
  try {
    if (bytes.length > MAX_SOURCE_BYTES || bytes.includes(0)) throw new Error();
    text = utf8.decode(bytes);
  } catch { throw new Error('目标必须是 UTF-8 文本文件：' + path); }
  return { stat, bytes, text, sha256: createHash('sha256').update(bytes).digest('hex') };
}

export async function listSourceFiles(repository, { prefix = '', limit = 80 } = {}) {
  if (typeof prefix !== 'string' || prefix.length > 256 || /[\p{Cc}\\]/u.test(prefix)
      || !Number.isSafeInteger(limit) || limit < 1 || limit > 200) throw new Error('源码列表参数无效。');
  const [head, staged] = await sourceEntries(repository, []);
  const candidates = [...head.keys()].filter(path => path.startsWith(prefix) && staged.has(path) && allowedSourcePath(path));
  const paths = [];
  for (const path of candidates) {
    if (paths.length >= limit) break;
    try { if (await regularSource(repository, path, true)) paths.push(path); } catch { /* Skip opaque or missing files. */ }
  }
  return { ok: true, paths, total: candidates.length, head: await sourceHead(repository) };
}

export async function readSourceFile(repository, { path, start = 1, lines = 120 }) {
  if (!allowedSourcePath(path) || !Number.isSafeInteger(start) || start < 1
      || !Number.isSafeInteger(lines) || lines < 1 || lines > 160) throw new Error('源码路径或行号无效。');
  const [head, staged] = await sourceEntries(repository, [path]);
  if (!head.has(path) || !staged.has(path)) throw new Error('仅可读取已跟踪的普通源码文件。');
  const source = await regularSource(repository, path);
  const rows = source.text.split(/\r?\n/);
  if (!rows.at(-1)) rows.pop();
  if (start > Math.max(1, rows.length)) throw new Error('起始行超出文件范围。');
  let text = '';
  let end = start - 1;
  let truncated = false;
  for (const row of rows.slice(start - 1, start - 1 + lines)) {
    const next = text + (end >= start ? '\n' : '') + row;
    if (Buffer.byteLength(next) > MAX_EXCERPT_BYTES) {
      if (end < start) text = Buffer.from(row).subarray(0, MAX_EXCERPT_BYTES - 3).toString('utf8').replace(/\uFFFD$/, '');
      truncated = true;
      break;
    }
    text = next;
    end++;
  }
  return { ok: true, path, start, end, totalLines: rows.length, text, truncated, sha256: source.sha256, head: await sourceHead(repository) };
}

async function isIgnored(repository, path) {
  const args = [...gitOptions, 'check-ignore', '-z', '--stdin'];
  const env = sourceProcessEnv();
  // Git check-ignore rejects the literal pathspec flag. The path grammar above
  // already excludes pathspec metacharacters and absolute paths.
  delete env.GIT_LITERAL_PATHSPECS;
  try { return Boolean(await sourceExec(repository.git, args, { cwd: repository.root, env, input: path + '\0' })); }
  catch (error) {
    if (error.code === 1) return false;
    throw new Error('无法核验新增文件的 Git 忽略规则。');
  }
}

async function validateTargets(repository, targets) {
  const targetPaths = [...targets.keys()];
  const [head, staged] = await sourceEntries(repository, targetPaths);
  const attributes = (await sourceGit(repository, ['check-attr', '-z', '--all', '--', ...targetPaths])).split('\0');
  if (attributes.some((value, i) => i % 3 === 1 && value === 'filter')) throw new Error('目标文件使用 Git 内容过滤器，无法安全验证。');
  const fingerprints = Object.create(null);
  for (const [path, metadata] of targets) {
    const base = head.get(path);
    const index = staged.get(path);
    if (metadata.kind === 'new') {
      const rawIndex = await sourceGit(repository, ['ls-files', '-z', '--', path]);
      if (base || rawIndex || await regularSource(repository, path, true)) throw new Error('新增文件的目标路径已存在：' + path);
      if (await isIgnored(repository, path)) throw new Error('不能覆盖被 Git 忽略的本机文件：' + path);
      fingerprints[path] = null;
      continue;
    }
    if (!base || !index) throw new Error('目标必须是已跟踪的普通文件：' + path);
    if (index.hash !== base.hash || index.mode !== base.mode) throw new Error('文件已有暂存改动：' + path);
    const source = await regularSource(repository, path);
    const current = (await sourceGit(repository, ['hash-object', '--path=' + path, '--stdin'], source.bytes)).trim();
    const executable = Boolean(source.stat.mode & 0o100);
    if ((!repository.linked && current !== base.hash) || (process.platform !== 'win32' && executable !== (base.mode === '100755'))) {
      throw new Error('文件已有工作树改动：' + path);
    }
    if ((metadata.oldHash && !current.startsWith(metadata.oldHash)) || (metadata.mode && base.mode !== metadata.mode)) {
      throw new Error('补丁基线与当前版本不匹配：' + path);
    }
    fingerprints[path] = source.sha256;
  }
  return fingerprints;
}

export async function handleSourcePatch(repository, raw, { apply = false, expectedHead, expectedFingerprints } = {}) {
  if (typeof raw !== 'string' && !Buffer.isBuffer(raw)) invalidPatch('需要 UTF-8 补丁。');
  const bytes = Buffer.from(raw);
  if (bytes.length > MAX_PATCH_BYTES) throw new Error('补丁不能超过 2 MiB。');
  const patch = bytes.subarray(bytes[0] === 0xef && bytes[1] === 0xbb && bytes[2] === 0xbf ? 3 : 0);
  const targets = patchTargets(patch);
  const head = await sourceHead(repository);
  if (repository.linked && apply && (head !== expectedHead || expectedFingerprints === null
      || typeof expectedFingerprints !== 'object' || Array.isArray(expectedFingerprints))) {
    throw new Error('补丁缺少匹配的确认基线，请重新预览。');
  }
  const fingerprints = await validateTargets(repository, targets);
  if (repository.linked && apply && (Object.keys(expectedFingerprints).length !== targets.size
      || [...targets.keys()].some(path => !Object.hasOwn(expectedFingerprints, path) || expectedFingerprints[path] !== fingerprints[path]))) {
    throw new Error('补丁预览后文件已有改动，请重新预览。');
  }

  const args = ['apply', '--whitespace=nowarn'];
  const stats = await sourceGit(repository, [...args, '--numstat', '-z', '-'], patch);
  const seen = new Set();
  for (const line of stats.split('\0').filter(Boolean)) {
    const match = /^\d+\t\d+\t(.+)$/.exec(line);
    if (!match || !targets.has(match[1]) || seen.has(match[1])) invalidPatch('Git 解析出的文件范围与标头不一致。');
    seen.add(match[1]);
  }
  if (seen.size !== targets.size) invalidPatch('Git 解析出的文件数量与标头不一致。');
  await sourceGit(repository, [...args, '--check', '-'], patch);
  if (apply) await sourceGit(repository, [...args, '-'], patch);
  return { ok: true, files: [...targets.keys()], head, fingerprints };
}

export async function runSourceCli(argv, dependencies = {}) {
  const { stdout = process.stdout } = dependencies;
  if (!argv.length || argv.includes('--help') || argv.includes('-h')) return stdout.write(HELP);
  if (argv[0] === 'worker') {
    const { runSourceWorker } = await import('./source-worker.mjs');
    return runSourceWorker(argv.slice(1), dependencies);
  }
  const [action, patchPath, option, repo, ...rest] = argv;
  if (!['check', 'apply'].includes(action) || !patchPath || patchPath.startsWith('-')
      || option !== '--repo' || !repo || repo.startsWith('-') || rest.length) {
    throw new Error('用法：learnhub source <check|apply> <补丁文件> --repo <仓库根目录>');
  }
  const input = resolve(patchPath);
  const info = await lstat(input).catch(() => null);
  if (!info?.isFile() || info.isSymbolicLink() || info.size > MAX_PATCH_BYTES) {
    throw new Error('补丁必须是大小不超过 2 MiB 的本地普通文件。');
  }
  const repository = await openSourceRepository(repo);
  const result = await handleSourcePatch(repository, await readFile(input), { apply: action === 'apply' });
  stdout.write(JSON.stringify({ ok: true, action, files: result.files }) + '\n');
}
