// SPDX-License-Identifier: Apache-2.0
// Runs one process. What to run is config.json; everything else goes over the app's two message handlers.
const tell = (m) => webkit.messageHandlers.box.postMessage(m);
const wire = (m) => webkit.messageHandlers.wire.postMessage(m);
const CHUNK = 32768; // as many arguments as String.fromCharCode takes safely
const encode = (bytes) => {
  let s = "";
  for (let k = 0; k < bytes.length; k += CHUNK) s += String.fromCharCode(...bytes.subarray(k, k + CHUNK));
  return btoa(s);
};
const decode = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
const fail = (e) => tell({ t: "fail", why: String((e && e.stack) || e).slice(0, 2000) });
addEventListener("error", (e) => fail(e.message));
addEventListener("unhandledrejection", (e) => fail(e.reason));

// A layer stays a file on the device: a block is fetched when it is first needed, and the most recent are kept.
const BLOCK = 1 << 20, KEPT = 48;
const layerReader = (index, size) => {
  const kept = new Map();
  const block = async (k) => {
    let b = kept.get(k);
    if (b) kept.delete(k);
    else b = new Uint8Array(await (await fetch(`layer?index=${index}&from=${k * BLOCK}&count=${BLOCK}`)).arrayBuffer());
    kept.set(k, b);
    if (kept.size > KEPT) kept.delete(kept.keys().next().value);
    return b;
  };
  return async (from, count) => {
    const out = new Uint8Array(Math.max(0, Math.min(count, size - from)));
    let n = 0;
    while (n < out.length) {
      const at = from + n, b = await block(Math.floor(at / BLOCK));
      const part = b.subarray(at % BLOCK, (at % BLOCK) + out.length - n);
      if (!part.length) break;
      out.set(part, n);
      n += part.length;
    }
    return out.subarray(0, n);
  };
};

const connect = async ({ name, port, read, write }) => {
  let id;
  try { id = await wire({ op: "open", name, port }); } catch { return; }
  (async () => { for (let b; (b = await read()); ) await wire({ op: "send", id, data: encode(b) }); })().catch(() => {});
  try {
    for (let s; (s = await wire({ op: "recv", id })); ) await write(decode(s));
  } catch {} finally { wire({ op: "close", id }).catch(() => {}); }
};

// Changes to the storage are gathered for a moment, so a file written in pieces is handed over once.
const GATHER_MS = 200;
const dirty = new Map();
let timer = 0;
const flush = () => {
  clearTimeout(timer);
  timer = 0;
  for (const [path, d] of dirty) tell(d === undefined ? { t: "gone", path } : d === null ? { t: "directory", path } : { t: "file", path, data: encode(d) });
  dirty.clear();
};

try {
  if (!WebAssembly.Suspending || !WebAssembly.promising) tell({ t: "unsupported" });
  else {
    const { createLinux } = await import("./nautra.mjs");
    const c = await (await fetch("config.json")).json();
    const now = new Set(c.storage?.immediately ?? []);
    const shelf = c.storage && {
      guest: c.storage.guest,
      files: new Map(Object.entries(c.storage.files).map(([k, v]) => [k, v === null ? null : decode(v)])),
      saved: (path, d) => { dirty.delete(path); dirty.set(path, d); if (now.has(path)) flush(); else timer ||= setTimeout(flush, GATHER_MS); },
    };
    const linux = await createLinux({
      shelf, connect,
      output: (fd, b) => tell({ t: "output", fd, data: encode(b) }),
      write: (s) => tell({ t: "kernel", text: s.trim() }),
      refused: (r) => tell({ t: "refused", kind: r.kind, name: r.text, port: r.port }),
      layers: c.layers.map((size, k) => ({ name: `layer${k}.tar`, size, read: layerReader(k, size) })),
      args: c.arguments, env: c.environment, names: c.names, memoryMiB: c.memoryMiB,
    });
    window.give = (s) => { linux.input(decode(s)); };
    window.finish = () => { linux.end(); };
    tell({ t: "up" });
    const code = await linux.done;
    flush();
    tell({ t: "exit", code: Number(code) });
  }
} catch (e) { fail(e); }
