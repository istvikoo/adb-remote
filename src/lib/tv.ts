import protobuf from "protobufjs/minimal.js";
import { invoke } from "./android";

type Keys = { client: number[]; server: number[] };
type Field = number | string | Uint8Array;
const IDLE_TIMEOUT = 20_000;
const delay = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

// Field numbers follow androidtvremote2's polo.proto and remotemessage.proto.
function message(fields: Record<number, Field>) {
  const writer = protobuf.Writer.create();
  for (const [field, value] of Object.entries(fields)) {
    const tag = Number(field) << 3;
    if (typeof value === "number") writer.uint32(tag).uint32(value);
    else if (typeof value === "string") writer.uint32(tag | 2).string(value);
    else writer.uint32(tag | 2).bytes(value);
  }
  return writer.finish();
}

function decode(bytes?: Uint8Array) {
  const reader = protobuf.Reader.create(bytes ?? new Uint8Array());
  const ints: Record<number, number> = {};
  const nested: Record<number, Uint8Array> = {};
  while (reader.pos < reader.len) {
    const tag = reader.uint32();
    const field = tag >>> 3;
    switch (tag & 7) {
      case 0:
        ints[field] = reader.uint32();
        break;
      case 2:
        nested[field] = reader.bytes();
        break;
      default:
        reader.skipType(tag & 7);
    }
  }
  return { ints, nested };
}

export class Tv {
  private token = crypto.randomUUID();
  private buffer: number[] = [];
  private closed = false;
  private features = 1 | 2 | 4 | 32 | 64;
  private ime?: number;
  private field?: number;
  private batchIme = 0;
  private batchField = 0;
  private lastWrite = 0;
  private writes = Promise.resolve();
  constructor(
    readonly host: string,
    private transport = invoke,
  ) {}

  private call<T>(op: string, data?: number[]) {
    if (this.closed && op !== "close") throw Error("TV disconnected");
    return this.transport<T>("tv", {
      token: this.token,
      host: this.host,
      op,
      data,
    });
  }

  close() {
    this.closed = true;
    return this.call("close").catch(() => {});
  }

  private send(fields: Record<number, Field>) {
    const frame = protobuf.Writer.create().bytes(message(fields)).finish();
    this.writes = this.writes.then(async () => {
      await this.call<void>("write", Array.from(frame));
      this.lastWrite = Date.now();
    });
    return this.writes;
  }

  private async receive(timeout = 5000) {
    const deadline = Date.now() + timeout;
    // The TV suppresses idle pings while receiving commands. Only extend
    // the control listener timeout, never pairing or startup deadlines.
    while (
      Date.now() < deadline ||
      (timeout === IDLE_TIMEOUT && Date.now() - this.lastWrite < timeout)
    ) {
      let size = 0;
      for (let i = 0; i < this.buffer.length; i++) {
        if (i >= 3) throw Error("Invalid TV frame");
        const byte = this.buffer[i];
        size |= (byte & 127) << (7 * i);
        if (byte & 128) continue;
        if (size > 65536) throw Error("TV frame too large");
        if (this.buffer.length < size + i + 1) break;
        const frame = this.buffer.splice(0, size + i + 1);
        return decode(Uint8Array.from(frame.slice(i + 1)));
      }
      const chunk = await this.call<number[]>("read");
      if (chunk.length) this.buffer.push(...chunk);
      else await delay(timeout > 5000 ? 150 : 35);
    }
    throw Error("TV response timed out");
  }

  private async exchange(tag: number, payload: Uint8Array, expected: number) {
    await this.send({ 1: 2, 2: 200, [tag]: payload });
    const { ints, nested } = await this.receive();
    if (ints[2] !== 200 || !nested[expected])
      throw Error("TV rejected pairing");
  }

  async connect(askPin?: () => Promise<string>, pairAgain = false) {
    const storageKey = "tv-key:" + this.host;
    let pinned = localStorage.getItem(storageKey);
    if (pairAgain || !pinned) {
      if (!askPin) throw Error("Pairing required");
      const keys = await this.call<Keys>("pair");
      const encoding = message({ 1: 3, 2: 6 });
      await this.exchange(10, message({ 1: "atvremote", 2: "ADB Remote" }), 11);
      await this.exchange(20, message({ 1: encoding, 3: 1 }), 20);
      await this.exchange(30, message({ 1: encoding, 2: 1 }), 31);
      const pin = await askPin();
      if (!pin) throw new DOMException("Pairing cancelled", "AbortError");
      if (!/^[a-f0-9]{6}$/i.test(pin)) throw new RangeError("Invalid TV code");
      const bytes = Uint8Array.from([
        ...keys.client,
        ...keys.server,
        parseInt(pin.slice(2, 4), 16),
        parseInt(pin.slice(4), 16),
      ]);
      const secret = new Uint8Array(
        await crypto.subtle.digest("SHA-256", bytes),
      );
      if (secret[0] !== parseInt(pin.slice(0, 2), 16))
        throw new RangeError("Incorrect TV code");
      await this.exchange(40, message({ 1: secret }), 41);
      pinned = JSON.stringify(keys.server);
      localStorage.setItem(storageKey, pinned);
      await this.call("close");
      this.buffer = [];
    }
    const keys = await this.call<Keys>("control");
    if (pinned !== JSON.stringify(keys.server))
      throw Error("TV key changed. Pair again.");
    const deadline = Date.now() + 8000;
    while (Date.now() < deadline) {
      if (await this.handle(5000)) return;
    }
    throw Error("TV startup timed out");
  }

  private async handle(timeout: number) {
    const { nested: msg } = await this.receive(timeout);
    if (msg[1]) {
      this.features &= decode(msg[1]).ints[1];
      if (!(this.features & 2)) throw Error("TV does not support keys");
      await this.send({
        1: message({
          1: this.features,
          2: message({ 3: 1, 4: "1", 5: "atvremote", 6: "1.0.0" }),
        }),
      });
    }
    if (msg[2]) await this.send({ 2: message({ 1: this.features }) });
    if (msg[3]) throw Error("TV rejected command");
    if (msg[8])
      await this.send({ 9: message({ 1: decode(msg[8]).ints[1] ?? 0 }) });
    if (msg[20]) {
      const status = decode(msg[20]).nested;
      this.ime = decode(status[1]).ints[1] || undefined;
      this.field = decode(status[2]).ints[1] || undefined;
      this.batchIme = this.batchField = 0;
    }
    if (msg[21]) {
      // Batch counters can differ from the focused editor's identifiers.
      const batch = decode(msg[21]).ints;
      this.batchIme = batch[1] ?? 0;
      this.batchField = batch[2] ?? 0;
    }
    if (msg[22]) {
      const field = decode(msg[22]).nested[2];
      if (field) this.field = decode(field).ints[1] ?? 0;
    }
    return !!msg[40];
  }

  async listen() {
    while (!this.closed) await this.handle(IDLE_TIMEOUT);
  }

  key(code: number, direction = 3) {
    return this.send({ 10: message({ 1: code, 2: direction }) });
  }

  text(value: string) {
    if (!(this.features & 4)) throw Error("TV keyboard unavailable");
    const edit = message({
      1: 1,
      2: message({ 1: value.length, 2: value.length, 3: value }),
    });
    return this.send({ 21: message({ 1: this.ime ?? this.batchIme, 2: this.field ?? this.batchField, 3: edit }) });
  }
}
