import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { mkdir, mkdtemp, readFile, rename, rm, symlink, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { Writable } from 'node:stream';
import test from 'node:test';
import { runCli } from '../bin/learnhub.mjs';
import { handleSourcePatch, listSourceFiles, openSourceRepository, readSourceFile } from '../src/source.mjs';
import { runSourceWorker, workerOrigin } from '../src/source-worker.mjs';

const component = 'frontend/src/components/Example.vue';
const docs = 'docs/合成 示例.md';
const theme = 'frontend/src/style.css';
const cliPackage = 'cli/package.json';
const route = 'frontend/src/router/index.js';
const layout = 'frontend/src/layout/AppLayout.vue';
const controller = 'backend/src/main/java/Synthetic.java';
const workflow = '.github/workflows/synthetic.yml';
const initial = 'before\nunchanged\n';

function git(root, args, input) {
  return execFileSync('git', ['-c', 'core.fsmonitor=false', ...args], {
    cwd: root, encoding: 'utf8', input, stdio: 'pipe', windowsHide: true,
  });
}

async function fixture(t) {
  const directory = await mkdtemp(join(tmpdir(), 'learnhub-source-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const root = join(directory, 'synthetic checkout');
  await mkdir(root);
  const put = async (path, content) => {
    await mkdir(dirname(join(root, path)), { recursive: true });
    await writeFile(join(root, path), content);
  };
  const get = path => readFile(join(root, path), 'utf8');
  git(root, ['init', '-q']);
  git(root, ['config', 'core.autocrlf', 'false']);
  git(root, ['config', 'user.name', 'Synthetic Example']);
  git(root, ['config', 'user.email', 'synthetic@example.invalid']);
  await Promise.all(Object.entries({
    [component]: initial, [docs]: initial, [theme]: initial,
    [route]: initial, [layout]: initial, [controller]: initial, [workflow]: initial,
    [cliPackage]: '{"name":"@luyiyanyumu/learnhub"}\n',
    'frontend/package.json': '{}\n', 'backend/pom.xml': '<project/>\n',
    'deploy/docker-compose.yml': 'services: {}\n',
  }).map(([path, content]) => put(path, content)));
  const commit = () => git(root, ['-c', 'commit.gpgSign=false', 'commit', '-qm', 'Synthetic example']);
  git(root, ['add', '.']);
  commit();

  let id = 0;
  async function run(action, patch, repo = root) {
    const input = join(directory, `synthetic patch ${++id}.diff`);
    await writeFile(input, patch);
    const lines = [];
    const stdout = new Writable({ write(chunk, _encoding, done) { lines.push(chunk.toString()); done(); } });
    await runCli(['source', action, input, '--repo', repo], { stdout });
    return JSON.parse(lines.join(''));
  }
  return { directory, root, put, get, run, commit, git: (args, input) => git(root, args, input) };
}

function change(path, { from = 'before', to = 'after', header = '' } = {}) {
  return `diff --git a/${path} b/${path}\n${header}--- a/${path}\n+++ b/${path}\n@@ -1,2 +1,2 @@\n-${from}\n+${to}\n unchanged\n`;
}

function addition(path) {
  return 'diff --git a/' + path + ' b/' + path + '\nnew file mode 100644\n--- /dev/null\n+++ b/' + path + '\n@@ -0,0 +1 @@\n+synthetic\n';
}

function deletion(path) {
  return 'diff --git a/' + path + ' b/' + path + '\ndeleted file mode 100644\n--- a/' + path + '\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-before\n-unchanged\n';
}

async function linkedCheckout(f) {
  const path = join(f.directory, 'synthetic linked workspace');
  f.git(['worktree', 'add', '-q', '--detach', path]);
  return path;
}

test('source check accepts a Git diff and apply only changes the working tree', async t => {
  const f = await fixture(t);
  const sample = 'after $(synthetic) & 合成示例\nunchanged\n';
  await f.put(component, sample);
  await f.put(docs, sample);
  const patch = f.git(['-c', 'core.quotePath=true', 'diff', '--', component, docs]);
  await f.put(component, initial);
  await f.put(docs, initial);
  const priorHead = f.git(['rev-parse', 'HEAD']);

  assert.deepEqual(await f.run('check', `\uFEFF${patch}`), { ok: true, action: 'check', files: [docs, component] });
  assert.equal(await f.get(component), initial);
  assert.equal(await f.get(docs), initial);
  assert.deepEqual(await f.run('apply', patch), { ok: true, action: 'apply', files: [docs, component] });
  assert.equal(await f.get(docs), sample);
  assert.equal(await f.get(component), sample);
  assert.equal(f.git(['diff', '--cached', '--name-only']), '');
  assert.equal(f.git(['rev-parse', 'HEAD']), priorHead);
});

test('source apply rejects a mismatched hunk without changing any other target', async t => {
  const f = await fixture(t);
  const patch = change(component) + change(theme, { from: 'old baseline' });
  await assert.rejects(f.run('apply', patch), /Git apply 执行失败/);
  assert.equal(await f.get(component), initial);
  assert.equal(await f.get(theme), initial);
  await assert.rejects(f.run('check', change(component, { header: 'index feedface..f00dcafe 100644\n' })), /补丁基线/);
});

test('source supports ordinary whole-repository text changes and adding or deleting files', async t => {
  const f = await fixture(t);
  const newPath = 'backend/src/test/java/AdditionalTest.java';
  const patch = [layout, route, controller, workflow].map(path => change(path)).join('')
    + addition(newPath) + deletion(theme);
  await f.run('check', patch);
  assert.equal(await f.get(layout), initial);
  assert.deepEqual((await f.run('apply', patch)).files, [layout, route, controller, workflow, newPath, theme]);
  for (const file of [layout, route, controller, workflow]) assert.equal(await f.get(file), 'after\nunchanged\n');
  assert.equal(await f.get(newPath), 'synthetic\n');
  await assert.rejects(f.get(theme), { code: 'ENOENT' });
  assert.equal(f.git(['diff', '--cached', '--name-only']), '');
});

test('source rejects paths outside scope and unsafe Git metadata', async t => {
  const f = await fixture(t);
  const ordinary = change(component);
  const blocked = [
    change('frontend/src/views/../../../backend/pom.xml'),
    change('frontend/src/views/.git/config'),
    change('frontend/src/components/old.js/../../Example.vue'),
    change('frontend/src/components/../components/Example.vue'),
    change('docs/../README.md'),
    change('docs/CON.md'),
    change('docs/example.json'),
    change('docs/untracked.md'),
    addition('deploy/.env'),
    addition('deploy/runtime/credentials.json'),
    addition('private.pfx'),
    addition('logs/synthetic.txt'),
    addition('new.exe'),
    addition('docs/Case.md') + addition('docs/case.md'),
    addition('frontend/src/run.sh').replace('100644', '100755'),
    ordinary.replace(`--- a/${component}`, '--- /dev/null'),
    ordinary.replace(`+++ b/${component}`, '+++ /dev/null'),
    change(component, { header: 'old mode 100644\nnew mode 120000\n' }),
    change(component, { header: 'similarity index 100%\nrename from original.vue\nrename to Example.vue\n' }),
    `diff --git a/${component} b/${component}\nGIT binary patch\nliteral 1\n`,
    ordinary + ordinary,
  ];
  for (const patch of blocked) await assert.rejects(f.run('apply', patch), /补丁格式或范围无效|已跟踪的普通文件/);
  assert.equal(await f.get(component), initial);
  assert.equal(f.git(['status', '--porcelain']), '');
});

test('source does not add paths covered by an ignore rule even if absent', async t => {
  const f = await fixture(t);
  await f.put('.gitignore', 'docs/private-development/\n');
  await assert.rejects(f.run('apply', addition('docs/private-development/example.txt')), /Git 忽略/);
  await assert.rejects(f.get('docs/private-development/example.txt'), { code: 'ENOENT' });
});

test('source protects both staged and unstaged changes even on an assumed-unchanged target', async t => {
  const f = await fixture(t);
  const patch = change(component);
  const changed = `${initial}local note\n`;
  f.git(['update-index', '--assume-unchanged', component]);
  await f.put(component, changed);
  await assert.rejects(f.run('apply', patch), /工作树改动/);
  assert.equal(await f.get(component), changed);

  f.git(['update-index', '--no-assume-unchanged', component]);
  f.git(['add', component]);
  await f.put(component, initial);
  await assert.rejects(f.run('apply', patch), /暂存改动/);
  assert.equal(await f.get(component), initial);
  assert.deepEqual(await f.run('check', change(theme)), { ok: true, action: 'check', files: [theme] });
});

test('source refuses an otherwise tracked target inside a symbolic directory', async t => {
  const f = await fixture(t);
  const targetDir = join(f.root, 'frontend', 'src', 'components');
  const outside = join(f.directory, 'outside');
  await rename(targetDir, outside);
  await symlink(outside, targetDir, process.platform === 'win32' ? 'junction' : 'dir');
  await assert.rejects(f.run('apply', change(component)), /上级目录不安全/);
  assert.equal(await readFile(join(outside, 'Example.vue'), 'utf8'), initial);
});

test('source verifies the LearnHub checkout root and its tracked package name', async t => {
  const f = await fixture(t);
  await assert.rejects(f.run('apply', change(component), join(f.root, 'frontend')), /仓库根目录/);
  await f.put(cliPackage, '{"name":"unrelated-project"}\n');
  f.git(['add', cliPackage]);
  f.commit();
  await assert.rejects(f.run('apply', change(component)), /不是 LearnHub 项目/);
  assert.equal(await f.get(component), initial);
});

test('source validates and applies on a checkout with CRLF conversion enabled', async t => {
  const f = await fixture(t);
  f.git(['config', 'core.autocrlf', 'true']);
  await f.put(component, initial.replaceAll('\n', '\r\n'));
  await f.run('check', change(component).replaceAll('\n', '\r\n'));
  await f.run('apply', change(component));
  assert.equal(await f.get(component), 'after\r\nunchanged\r\n');
});

test('source rejects a custom content filter regardless of its driver name', async t => {
  const f = await fixture(t);
  for (const name of ['unset', 'unspecified']) {
    await f.put('.gitattributes', `${component} filter=${name}\n`);
    await assert.rejects(f.run('apply', change(component)), /Git 内容过滤器/);
  }
  assert.equal(await f.get(component), initial);
});

test('linked source workspace pins exact reviewed content and permits later edits to a tracked file', async t => {
  const f = await fixture(t);
  await f.put('deploy/.env', 'SYNTHETIC_PRIVATE_CONFIG=example\n');
  f.git(['add', '--force', 'deploy/.env']);
  f.commit();
  const root = await linkedCheckout(f);
  await assert.rejects(openSourceRepository(f.root, { linked: true }), /独立/);
  const repository = await openSourceRepository(root, { linked: true });
  assert.deepEqual((await listSourceFiles(repository, { prefix: 'frontend/src/layout/' })).paths, [layout]);
  assert.ok(!(await listSourceFiles(repository, { prefix: 'deploy/' })).paths.includes('deploy/.env'));
  await assert.rejects(readSourceFile(repository, { path: 'deploy/.env' }), /源码路径/);
  assert.equal((await readSourceFile(repository, { path: layout, start: 2 })).text, 'unchanged');
  const first = change(layout);
  const preview = await handleSourcePatch(repository, first);
  await assert.rejects(handleSourcePatch(repository, first, { apply: true }), /确认基线/);
  await writeFile(join(root, layout), initial + 'local\n');
  await assert.rejects(handleSourcePatch(repository, first, {
    apply: true, expectedHead: preview.head, expectedFingerprints: preview.fingerprints,
  }), /预览后文件已有改动/);
  await writeFile(join(root, layout), initial);
  await handleSourcePatch(repository, first, {
    apply: true, expectedHead: preview.head, expectedFingerprints: preview.fingerprints,
  });
  const second = change(layout, { from: 'after', to: 'follow-up' });
  const next = await handleSourcePatch(repository, second);
  await handleSourcePatch(repository, second, {
    apply: true, expectedHead: next.head, expectedFingerprints: next.fingerprints,
  });
  assert.equal(await readFile(join(root, layout), 'utf8'), 'follow-up\nunchanged\n');
  assert.equal(await f.get(layout), initial);
});

test('source worker uses loopback and runs fixed commands through available terminals', async t => {
  const f = await fixture(t);
  f.git(['config', 'filter.synthetic.clean', 'echo filtered-synthetic-output']);
  f.git(['config', 'filter.synthetic.smudge', 'echo filtered-synthetic-output']);
  f.git(['config', 'filter.synthetic.required', 'true']);
  const root = await linkedCheckout(f);
  await writeFile(join(root, '.gitattributes'), layout + ' filter=synthetic\n');
  await writeFile(join(root, layout), 'after\nunchanged\n');
  const tokenFile = join(f.directory, 'synthetic-worker-token');
  const token = 'ae'.repeat(32);
  await writeFile(tokenFile, token + '\n');
  for (const rejected of ['http://example.invalid', 'http://127.0.0.1/path', 'http://user:pass@localhost', 'http://127.0.0.1?bad', 'file://127.0.0.1']) {
    assert.throws(() => workerOrigin(rejected), /本机/);
  }
  assert.equal(workerOrigin('http://localhost:8890'), 'http://127.0.0.1:8890');
  const controller = new AbortController();
  const completed = new Map();
  let shells;
  let jobs;
  const reply = data => new Response(JSON.stringify({ code: 200, data }));
  const fetch = async (url, request) => {
    assert.equal(request.redirect, 'error');
    assert.equal(request.headers.authorization, 'Bearer ' + token);
    const body = JSON.parse(request.body);
    assert.match(body.workerId, /^[0-9a-f-]{36}$/);
    if (url.endsWith('/poll')) {
      if (!jobs) {
        shells = body.shells;
        jobs = [
          { jobId: 'read', operation: 'read', payload: { path: layout } },
          ...shells.flatMap(shell => ['version', 'status', 'diff'].map(operation => ({
            jobId: shell + '-' + operation, operation: 'terminal', payload: { shell, operation },
          }))),
          { jobId: 'unsupported', operation: 'terminal', payload: { shell: 'bash', operation: 'other' } },
        ];
      }
      if (!jobs.length) controller.abort();
      return reply(jobs.shift() ?? null);
    }
    assert.ok(url.endsWith('/complete'));
    completed.set(body.jobId, body.result);
    return reply(true);
  };
  await runSourceWorker(['--repo', root, '--base-url', 'http://localhost:8890', '--token-file', tokenFile], {
    signal: AbortSignal.any([controller.signal, AbortSignal.timeout(40_000)]), fetch, stderr: { write() {} },
  });
  t.diagnostic('verified terminals: ' + (shells ?? []).join(', '));
  if (process.platform === 'win32') assert.ok(shells.includes('cmd') && shells.includes('powershell'), shells.join(', '));
  else assert.ok(shells.includes('bash'));
  assert.match(completed.get('read').text, /after/);
  for (const shell of shells) {
    assert.match(completed.get(shell + '-version').output, /^git version/m);
    assert.match(completed.get(shell + '-status').output, /AppLayout\.vue/);
    assert.match(completed.get(shell + '-diff').output, /^\+after$/m);
    assert.doesNotMatch(completed.get(shell + '-diff').output, /filtered-synthetic-output/);
  }
  assert.equal(completed.get('unsupported').ok, false);
});

test('a source worker uses its loopback connection to apply the exact checked patch in the linked worktree', async t => {
  const f = await fixture(t);
  const root = await linkedCheckout(f);
  const token = 'af'.repeat(32);
  const tokenFile = join(f.directory, 'local-pairing-token');
  await writeFile(tokenFile, token + '\n');
  const patch = change(route);
  const controller = new AbortController();
  const results = new Map();
  const seen = new Set();
  const errors = [];
  const server = createServer(async (request, response) => {
    try {
      assert.equal(request.method, 'POST');
      assert.equal(request.headers.authorization, 'Bearer ' + token);
      let raw = '';
      for await (const chunk of request) raw += chunk;
      const input = JSON.parse(raw);
      let data = true;
      if (request.url.endsWith('/poll')) {
        if (!seen.has('check')) {
          seen.add('check');
          data = { jobId: 'check', operation: 'check', payload: { patch } };
        } else if (!seen.has('apply') && results.get('check')?.ok) {
          const { head, fingerprints } = results.get('check');
          assert.equal(await readFile(join(root, route), 'utf8'), initial);
          seen.add('apply');
          data = { jobId: 'apply', operation: 'apply', payload: { patch, head, fingerprints } };
        } else data = null;
      } else {
        assert.ok(request.url.endsWith('/complete'));
        results.set(input.jobId, input.result);
      }
      response.writeHead(200, { 'content-type': 'application/json' }).end(JSON.stringify({ code: 200, data }));
      if (results.has('apply')) controller.abort();
    } catch (error) {
      errors.push(error);
      response.writeHead(500).end();
      controller.abort();
    }
  });
  t.after(() => new Promise(resolve => server.close(resolve)));
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const url = 'http://127.0.0.1:' + server.address().port;
  await runSourceWorker(['--repo', root, '--base-url', url, '--token-file', tokenFile], {
    signal: AbortSignal.any([controller.signal, AbortSignal.timeout(35_000)]), stderr: { write() {} },
  });
  assert.deepEqual(errors, []);
  assert.equal(results.get('check')?.ok, true, results.get('check')?.error);
  assert.equal(results.get('apply')?.ok, true, results.get('apply')?.error);
  assert.equal(await readFile(join(root, route), 'utf8'), 'after\nunchanged\n');
  assert.equal(await f.get(route), initial);
});
