// SPDX-License-Identifier: Apache-2.0
// All web views of an app share one thread for their pages, so the program runs in a worker, which has its own.
// The page only passes on what goes between the worker and the app.
const worker = new Worker("android.mjs", { type: "module" });
worker.onmessage = ({ data: { ask, m } }) => (ask ? bridge.wire(ask, m) : bridge.tell(m));
worker.onerror = (e) => bridge.tell(JSON.stringify({ t: "fail", why: e.message || "the worker did not start" }));
const pass = (call) => (...given) => worker.postMessage([call, ...given]);
const give = pass("give"), finish = pass("finish"), answer = pass("answer");
