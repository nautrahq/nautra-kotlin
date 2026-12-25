// SPDX-License-Identifier: Apache-2.0
// Gives box.mjs, which is NautraKit's as it is, what it finds in WebKit: two message handlers and a window.
let last = 0;
const asked = new Map();
globalThis.window = globalThis;
globalThis.webkit = {
  messageHandlers: {
    box: { postMessage: (m) => postMessage({ m: JSON.stringify(m) }) },
    wire: { postMessage: (m) => new Promise((resolve, reject) => { asked.set(++last, { resolve, reject }); postMessage({ ask: last, m: JSON.stringify(m) }); }) },
  },
};
const answer = (id, value, error) => {
  const a = asked.get(id);
  asked.delete(id);
  if (error === null) a?.resolve(value);
  else a?.reject(new Error(error));
};
onmessage = ({ data: [call, ...given] }) => (call === "answer" ? answer : globalThis[call])(...given);
await import("./box.mjs");
