import { test, after } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createServer } from "vite";

const vite = await createServer({
  configFile: false,
  server: { middlewareMode: true, hmr: false },
});
after(() => vite.close());
const { Tv } = await vite.ssrLoadModule("/src/lib/tv.ts");
const storage = new Map();
Object.defineProperty(globalThis, "localStorage", {
  value: {
    getItem: (key) => storage.get(key),
    setItem: (key, value) => storage.set(key, value),
  },
});
const keys = { client: [1, 2, 3], server: [4, 5, 6] };
const secret = createHash("sha256")
  .update(Buffer.from([1, 2, 3, 4, 5, 6, 0xab, 0xcd]))
  .digest();
const pin = secret.toString("hex").slice(0, 2) + "ABCD";
const startup = [4, 10, 2, 8, 103, 2, 18, 0, 4, 66, 2, 8, 5, 3, 194, 2, 0];
const ack = (tag) => {
  const body = [8, 2, 16, 200, 1, ...tag, 0];
  return [body.length, ...body];
};

test("pair, handle fragmented and combined frames, ping, hold, send Unicode and reconnect", async () => {
  const writes = [];
  const reads = [
    ack([90]),
    ack([162, 1]),
    ack([250, 1]),
    ack([202, 2]),
    startup.slice(0, 2),
    startup.slice(2),
    startup,
  ];
  const transport = async (_, { op, data }) => {
    if (op === "read") return reads.shift();
    if (op === "write") writes.push(data);
    if (op === "control" || op === "pair") return keys;
  };
  const client = new Tv("tv", transport);
  await client.connect(async () => pin);
  assert.deepEqual(writes[3].slice(-32), Array.from(secret));
  assert.deepEqual(writes[6], [4, 74, 2, 8, 5]);
  await client.key(23, 1);
  await client.key(23, 2);
  assert.deepEqual(writes[7], [6, 82, 4, 8, 23, 16, 1]);
  assert.deepEqual(writes[8], [6, 82, 4, 8, 23, 16, 2]);
  await client.text("Їжак");
  assert.ok(Buffer.from(writes[9]).includes("Їжак"));
  await client.close();
  await new Tv("tv", transport).connect();
  assert.equal(reads.length, 0);
});

test("reject changed server before sending control data", async () => {
  storage.set("tv-key:other", "[7]");
  await assert.rejects(
    new Tv("other", async () => keys).connect(),
    /key changed/,
  );
});

test("reject incorrect PIN before sending secret", async () => {
  const reads = [ack([90]), ack([162, 1]), ack([250, 1])];
  const client = new Tv("new", async (_, { op }) =>
    op === "read" ? reads.shift() : keys,
  );
  await assert.rejects(
    client.connect(async () => (pin.startsWith("00") ? "11" : "00") + "ABCD"),
    /Incorrect/,
  );
  assert.equal(storage.has("tv-key:new"), false);
});

test("active control survives missing idle pings and still times out when idle", async (t) => {
  let now = 100000;
  t.mock.method(Date, "now", () => now);
  const writes = [];
  let reads = 0;
  const client = new Tv("active", async (_, { op, data }) => {
    if (op === "write") writes.push(data);
    if (op !== "read") return;
    if (++reads === 1) {
      now += 18000;
      await client.key(22);
      now += 3000;
      return [4, 66, 2, 8, 7];
    }
    now += 21000;
    return [];
  });
  await assert.rejects(client.listen(), /timed out/);
  assert.deepEqual(writes.at(-1), [4, 74, 2, 8, 7]);
  assert.equal(reads, 2);
});

test("Mi TV batch edits do not overwrite focused editor counters", async () => {
  storage.set("tv-key:mi", JSON.stringify(keys.server));
  const reads = [
    // Editor (45, 28), then batch (1, 0), followed by RemoteStart.
    [11, 162, 1, 8, 10, 2, 8, 45, 18, 2, 8, 28,
      7, 170, 1, 4, 8, 1, 16, 0, 3, 194, 2, 0],
  ];
  let sent;
  const client = new Tv("mi", async (_, { op, data }) => {
    if (op === "control") return keys;
    if (op === "read") return reads.shift();
    if (op === "write") sent = data;
  });
  await client.connect();
  await client.text("Їжак");
  assert.deepEqual(sent.slice(4, 8), [8, 45, 16, 28]);
  assert.ok(Buffer.from(sent).includes("Їжак"));
  await client.close();
});
