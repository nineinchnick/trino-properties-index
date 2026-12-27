#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import { execFileSync } from "node:child_process";

const REPO_ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");
const HTML_TEXT = fs.readFileSync(path.join(REPO_ROOT, "index.html"), "utf8");
const SCRIPT_TEXT = HTML_TEXT.match(/<script id="app-script">([\s\S]*?)<\/script>/)[1];

function createFakeElement(tag = "div") {
  const el = {
    tagName: tag.toUpperCase(),
    id: "",
    value: "",
    checked: true,
    disabled: false,
    className: "",
    textContent: "",
    href: "",
    target: "",
    rel: "",
    children: [],
    options: [],
    attributes: new Map(),
    listeners: new Map(),
    set innerHTML(val) {
      this._innerHTML = val;
      if (val === "") {
        this.children = [];
        this.options = [];
      }
    },
    get innerHTML() {
      return this._innerHTML || "";
    },
    setAttribute(k, v) {
      this.attributes.set(k, String(v));
    },
    getAttribute(k) {
      return this.attributes.get(k);
    },
    appendChild(child) {
      if (child.tagName === "FRAGMENT") {
        for (const c of child.children) {
          this.children.push(c);
        }
        return child;
      }
      this.children.push(child);
      if (child.tagName === "OPTION") {
        this.options.push(child);
      }
      return child;
    },
    addEventListener(type, fn) {
      if (!this.listeners.has(type)) {
        this.listeners.set(type, []);
      }
      this.listeners.get(type).push(fn);
    },
    async trigger(type, event = { preventDefault() {} }) {
      for (const fn of this.listeners.get(type) || []) {
        await fn(event);
      }
    }
  };
  return el;
}

function bootApp({ search = "", fetchImpl, protocol = "https:" }) {
  const elements = new Map([
    ["diff-form", createFakeElement("form")],
    ["source", createFakeElement("select")],
    ["target", createFakeElement("select")],
    ["plugin", createFakeElement("select")],
    ["search", createFakeElement("input")],
    ["compare-btn", createFakeElement("button")],
    ["show-removed", createFakeElement("input")],
    ["show-deprecated", createFakeElement("input")],
    ["show-already-deprecated", Object.assign(createFakeElement("input"), { checked: false })],
    ["show-added", createFakeElement("input")],
    ["count-removed", createFakeElement("span")],
    ["count-deprecated", createFakeElement("span")],
    ["count-already-deprecated", createFakeElement("span")],
    ["count-added", createFakeElement("span")],
    ["status", createFakeElement("p")],
    ["results", createFakeElement("div")],
    ["meta-pill", createFakeElement("span")],
    ["theme-toggle", createFakeElement("button")]
  ]);

  const storage = new Map();
  let replacedUrl = null;
  const timers = [];
  const sandbox = {
    URLSearchParams,
    AbortController,
    Map,
    Set,
    Array,
    Number,
    String,
    Object,
    Date,
    Promise,
    Error,
    console,
    fetch: fetchImpl,
    localStorage: {
      getItem: k => (storage.has(k) ? storage.get(k) : null),
      setItem: (k, v) => storage.set(k, String(v)),
      removeItem: k => storage.delete(k)
    },
    setTimeout(fn) {
      timers.push(fn);
      return timers.length;
    },
    clearTimeout() {},
    window: {
      location: { pathname: "/", search, protocol },
      history: {
        replaceState(_s, _t, url) {
          replacedUrl = url;
        }
      },
      matchMedia: () => ({ matches: false, addEventListener() {} }),
      addEventListener() {}
    },
    document: {
      documentElement: { dataset: {} },
      getElementById(id) {
        return elements.get(id);
      },
      createElement(tag) {
        return createFakeElement(tag);
      },
      createDocumentFragment() {
        return createFakeElement("fragment");
      }
    }
  };
  vm.createContext(sandbox);
  // Strip automatic init() call so tests can await init() explicitly.
  const withoutAutoInit = SCRIPT_TEXT.replace(/\n\s*init\(\);\s*$/, "\n");
  vm.runInContext(withoutAutoInit, sandbox);
  return {
    sandbox,
    elements,
    flushTimers: () => {
      while (timers.length > 0) {
        timers.shift()();
      }
    },
    getReplacedUrl: () => replacedUrl
  };
}

function makeResponse(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async text() {
      return typeof body === "string" ? body : JSON.stringify(body);
    },
    async json() {
      return typeof body === "string" ? JSON.parse(body) : body;
    }
  };
}

// 1. CSV parser validation and multiline / quoted / duplicate handling
{
  const { sandbox } = bootApp({ fetchImpl: async () => makeResponse("") });
  const csv = [
    "version,jar,plugin,config,description,is_deprecated",
    '480,main.jar,,"opt.a","Line 1\n""quoted"", comma",false',
    '480,main.jar,,"opt.a","",true',
    '480,main.jar,hive,"hive.opt","Desc",false'
  ].join("\n");
  const parsed = sandbox.parseCsv(csv, 480, "properties/480.csv");
  assert.equal(parsed.size, 2);
  const optA = parsed.get("\0opt.a");
  assert.equal(optA.description, 'Line 1\n"quoted", comma');
  assert.equal(optA.deprecated, true);

  assert.throws(() => sandbox.parseCsv("", 480, "480.csv"), /empty/);
  assert.throws(() => sandbox.parseCsv("bad,header\n1,2\n", 480, "480.csv"), /unexpected CSV header/);
  assert.throws(
    () => sandbox.parseCsv('version,jar,plugin,config,description,is_deprecated\n480,j,,a,"unterminated,false', 480, "480.csv"),
    /unterminated/
  );
  assert.throws(
    () => sandbox.parseCsv('version,jar,plugin,config,description,is_deprecated\n481,j,,a,"",false\n', 480, "480.csv"),
    /unexpected version/
  );
  assert.throws(
    () => sandbox.parseCsv("version,jar,plugin,config,description,is_deprecated\n", 480, "480.csv"),
    /contains no properties/
  );
}

// 2. Transient properties, skipped versions, and historical deprecated-since attribution
{
  const files = {
    "properties/versions.json": [401, 403, 405],
    "properties/deprecated-since.json": { "": { "old.dep": 400 } },
    "properties/401.csv": [
      "version,jar,plugin,config,description,is_deprecated",
      '401,j,,"old.dep","Old",true',
      '401,j,,"keep.prop","Keep",false'
    ].join("\n"),
    "properties/403.csv": [
      "version,jar,plugin,config,description,is_deprecated",
      '403,j,,"old.dep","Old",true',
      '403,j,,"keep.prop","Keep",false',
      '403,j,memsql,"transient.prop","Only 403",false'
    ].join("\n"),
    "properties/405.csv": [
      "version,jar,plugin,config,description,is_deprecated",
      '405,j,,"old.dep","Old",true',
      '405,j,,"keep.prop","Keep",false'
    ].join("\n")
  };

  const { sandbox, elements } = bootApp({
    search: "?source=401&target=405",
    fetchImpl: async url => makeResponse(files[url])
  });
  await sandbox.init();
  assert.equal(elements.get("count-added").textContent, "(1)");
  assert.equal(elements.get("count-removed").textContent, "(1)");
  assert.equal(elements.get("count-deprecated").textContent, "(0)");
  assert.equal(elements.get("count-already-deprecated").textContent, "(1)");

  // Pre-existing deprecations from <= source are hidden by default so 401->405 only shows 403/405
  const statusText = elements.get("status").textContent;
  assert.match(statusText, /Showing 2 changes between Trino 401 and 405/);
  const diff = sandbox.computeDiff([
    { version: 401, entries: sandbox.parseCsv(files["properties/401.csv"], 401) },
    { version: 403, entries: sandbox.parseCsv(files["properties/403.csv"], 403) },
    { version: 405, entries: sandbox.parseCsv(files["properties/405.csv"], 405) }
  ]);
  assert.deepEqual(
    Array.from(diff, d => [d.status, d.version, d.plugin, d.config]),
    [
      ["already-deprecated", 400, "", "old.dep"],
      ["added", 403, "memsql", "transient.prop"],
      ["removed", 405, "memsql", "transient.prop"]
    ]
  );
}

// 3. Overlapping comparisons: slow earlier request must not overwrite newer result
{
  let resolveSlow401;
  const csv401 = 'version,jar,plugin,config,description,is_deprecated\n401,j,,"a","",false\n';
  const csv402 = 'version,jar,plugin,config,description,is_deprecated\n402,j,,"b","",false\n';
  const csv403 = 'version,jar,plugin,config,description,is_deprecated\n403,j,,"b","",false\n403,j,,"c","",false\n';

  const { sandbox, elements } = bootApp({
    search: "?source=402&target=403",
    fetchImpl: async (url, opts) => {
      if (url === "properties/versions.json") return makeResponse([401, 402, 403]);
      if (url === "properties/deprecated-since.json") return makeResponse({});
      if (url === "properties/401.csv") {
        return await new Promise((resolve, reject) => {
          resolveSlow401 = () => resolve(makeResponse(csv401));
          opts?.signal?.addEventListener("abort", () => {
            const err = new Error("Aborted");
            err.name = "AbortError";
            reject(err);
          });
        });
      }
      if (url === "properties/402.csv") return makeResponse(csv402);
      if (url === "properties/403.csv") return makeResponse(csv403);
      return makeResponse("", 404);
    }
  });
  await sandbox.init();
  assert.equal(elements.get("count-added").textContent, "(1)");

  // Start slow 401->403, then immediately switch back to 402->403
  elements.get("source").value = "401";
  const slowPromise = sandbox.runCompare();
  elements.get("source").value = "402";
  await sandbox.runCompare();
  if (resolveSlow401) resolveSlow401();
  await slowPromise;

  assert.match(elements.get("status").textContent, /Showing 1 changes between Trino 402 and 403/);
  assert.equal(elements.get("count-removed").textContent, "(0)");
  assert.equal(elements.get("count-added").textContent, "(1)");
}

// 4. Invalid range clears previous results and filter change does not revive stale diff
{
  const files = {
    "properties/versions.json": [402, 403],
    "properties/deprecated-since.json": {},
    "properties/402.csv": 'version,jar,plugin,config,description,is_deprecated\n402,j,,"a","",false\n',
    "properties/403.csv": 'version,jar,plugin,config,description,is_deprecated\n403,j,,"b","",false\n'
  };
  const { sandbox, elements, flushTimers } = bootApp({
    fetchImpl: async url => makeResponse(files[url])
  });
  await sandbox.init();
  assert.equal(elements.get("count-removed").textContent, "(1)");

  elements.get("source").value = "403";
  elements.get("target").value = "403";
  await sandbox.runCompare();
  assert.match(elements.get("status").textContent, /Source version must be lower/);
  assert.equal(elements.get("count-removed").textContent, "(0)");
  assert.equal(elements.get("results").children.length, 0);

  // Changing search must not revive old results or overwrite error status
  elements.get("search").value = "a";
  await elements.get("search").trigger("input");
  flushTimers();
  assert.match(elements.get("status").textContent, /Source version must be lower/);
  assert.equal(elements.get("results").children.length, 0);
}

// 5. Sibling worker error stays visible (not overwritten by progress)
{
  let resolveSlow;
  const { sandbox, elements } = bootApp({
    search: "?source=401&target=403",
    fetchImpl: async (url, opts) => {
      if (url === "properties/versions.json") return makeResponse([401, 402, 403]);
      if (url === "properties/deprecated-since.json") return makeResponse({});
      if (url === "properties/402.csv") return makeResponse("", 404);
      if (url === "properties/401.csv") {
        return await new Promise((resolve, reject) => {
          resolveSlow = () => resolve(makeResponse('version,jar,plugin,config,description,is_deprecated\n401,j,,"a","",false\n'));
          opts?.signal?.addEventListener("abort", () => {
            const err = new Error("Aborted");
            err.name = "AbortError";
            reject(err);
          });
        });
      }
      return makeResponse('version,jar,plugin,config,description,is_deprecated\n403,j,,"a","",false\n');
    }
  });
  await sandbox.init();
  if (resolveSlow) resolveSlow();
  assert.match(elements.get("status").textContent, /HTTP 404/);
  assert.equal(elements.get("status").getAttribute("role"), "alert");
}

// 6. URL parameter edge cases and connector filter preservation
{
  const files = {
    "properties/versions.json": [401, 403, 405],
    "properties/deprecated-since.json": {},
    "properties/401.csv": 'version,jar,plugin,config,description,is_deprecated\n401,j,,"a","",false\n',
    "properties/403.csv": 'version,jar,plugin,config,description,is_deprecated\n403,j,,"b","",false\n',
    "properties/405.csv": 'version,jar,plugin,config,description,is_deprecated\n405,j,,"b","",false\n'
  };

  // Invalid target=404 shows explicit error
  {
    const { sandbox, elements } = bootApp({
      search: "?target=404",
      fetchImpl: async url => makeResponse(files[url])
    });
    await sandbox.init();
    assert.match(elements.get("status").textContent, /Target version '404' is not in the index/);
  }

  // Valid older target without source picks predecessor (403 -> source 401)
  {
    const { sandbox, elements } = bootApp({
      search: "?target=403&plugin=hive&status=bogus",
      fetchImpl: async url => makeResponse(files[url])
    });
    await sandbox.init();
    assert.equal(elements.get("source").value, "401");
    assert.equal(elements.get("target").value, "403");
    // Unknown status ignored -> checkboxes stay checked
    assert.equal(elements.get("show-removed").checked, true);
    // Requested connector preserved even when it has 0 changes
    assert.equal(elements.get("plugin").value, "hive");
    assert.equal(elements.get("count-removed").textContent, "(0)");
  }

  // Explicitly empty status unchecks all checkboxes
  {
    const { sandbox, elements } = bootApp({
      search: "?source=401&target=403&status=",
      fetchImpl: async url => makeResponse(files[url])
    });
    await sandbox.init();
    assert.equal(elements.get("show-removed").checked, false);
    assert.equal(elements.get("show-deprecated").checked, false);
    assert.equal(elements.get("show-already-deprecated").checked, false);
    assert.equal(elements.get("show-added").checked, false);
  }

  // Fewer than 2 indexed versions
  {
    const { sandbox, elements } = bootApp({
      fetchImpl: async url =>
        url === "properties/versions.json" ? makeResponse([484]) : makeResponse({})
    });
    await sandbox.init();
    assert.match(elements.get("status").textContent, /At least two indexed Trino versions/);
    assert.equal(elements.get("compare-btn").disabled, true);
  }
}

// 7. Manifest generation ignores non-numeric CSVs and handles empty directory
{
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "trino-props-manifest-"));
  const propsDir = path.join(tmpDir, "properties");
  const targetDir = path.join(tmpDir, "target");
  fs.mkdirSync(propsDir);
  fs.mkdirSync(targetDir);
  fs.copyFileSync(path.join(REPO_ROOT, "properties", "update.sh"), path.join(propsDir, "update.sh"));
  fs.writeFileSync(path.join(targetDir, "trino-properties-index-0.1-executable.jar"), "");
  fs.chmodSync(path.join(targetDir, "trino-properties-index-0.1-executable.jar"), 0o755);

  // Empty directory -> versions.json=[], deprecated-since.json={}
  execFileSync("bash", [path.join(propsDir, "update.sh"), "-s", "485", "-t", "484"], { cwd: tmpDir });
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(propsDir, "versions.json"), "utf8")), []);
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(propsDir, "deprecated-since.json"), "utf8")), {});

  // Valid numeric CSVs + bogus backup CSV
  fs.writeFileSync(
    path.join(propsDir, "480.csv"),
    'version,jar,plugin,config,description,is_deprecated\n480,j,,"dep.opt","",true\n'
  );
  fs.writeFileSync(
    path.join(propsDir, "481.csv"),
    'version,jar,plugin,config,description,is_deprecated\n481,j,,"dep.opt","",true\n'
  );
  fs.writeFileSync(
    path.join(propsDir, "481-backup.csv"),
    'version,jar,plugin,config,description,is_deprecated\n481,j,,"ignored","",false\n'
  );
  execFileSync("bash", [path.join(propsDir, "update.sh"), "-s", "482", "-t", "481"], { cwd: tmpDir });
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(propsDir, "versions.json"), "utf8")), [480, 481]);
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(propsDir, "deprecated-since.json"), "utf8")), {
    "": { "dep.opt": 480 }
  });
  fs.rmSync(tmpDir, { recursive: true, force: true });
}

// 8. Theme toggle persists under shared trino-index-theme key
{
  const { sandbox, elements } = bootApp({ fetchImpl: async () => makeResponse([]) });
  const toggle = elements.get("theme-toggle");
  assert.equal(sandbox.getEffectiveTheme(), "dark");
  assert.equal(toggle.textContent, "Light theme");

  await toggle.trigger("click");
  assert.equal(sandbox.document.documentElement.dataset.theme, "light");
  assert.equal(sandbox.localStorage.getItem("trino-index-theme"), "light");
  assert.equal(toggle.textContent, "Dark theme");

  await toggle.trigger("click");
  assert.equal(sandbox.document.documentElement.dataset.theme, "dark");
  assert.equal(sandbox.localStorage.getItem("trino-index-theme"), "dark");
  assert.equal(toggle.textContent, "Light theme");
}

console.log("ALL WEB UI TESTS PASSED!");
