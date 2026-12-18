<script lang="ts">
  import { Tv } from "$lib/tv";
  import { Channel } from "@tauri-apps/api/core";
  import { getCurrentWindow, LogicalSize } from "@tauri-apps/api/window";
  import { onMount } from "svelte";
  import Updates from "$lib/Updates.svelte";
  import Console from "$lib/Console.svelte";
  import Apps from "$lib/Apps.svelte";
  import Tools from "$lib/Tools.svelte";

  type Device = { serial: string; state: string; model: string | null };

  import { KEY, keyFor } from "$lib/keys";

  import { android, invoke } from "$lib/android";

  // Android fonts render some remote keys as emoji or missing glyphs.
  const icons: Record<number, string> = {
    [KEY.up]: "M5 15l7-7 7 7",
    [KEY.down]: "M5 9l7 7 7-7",
    [KEY.left]: "M15 5l-7 7 7 7",
    [KEY.right]: "M9 5l7 7-7 7",
    [KEY.volUp]: "M4 12h16 M12 4v16",
    [KEY.volDown]: "M4 12h16",
    [KEY.power]: "M12 2v10 M6 5a9 9 0 1 0 12 0",
    [KEY.home]: "M3 10l9-8 9 8v11h-7v-7h-4v7H3z",
    [KEY.back]: "M9 5l-6 6 6 6 M3 11h12a6 6 0 0 1 6 6v2",
    [KEY.menu]: "M3 5h18 M3 12h18 M3 19h18",
    [KEY.prev]: "M5 4v16 M19 4L7 12l12 8z",
    [KEY.next]: "M19 4v16 M5 4l12 8-12 8z",
    [KEY.rewind]: "M12 5l-10 7 10 7z M22 5l-10 7 10 7z",
    [KEY.forward]: "M2 5l10 7-10 7z M12 5l10 7-10 7z",
    [KEY.playPause]: "M3 5l9 7-9 7z M16 5v14 M21 5v14",
    [KEY.del]: "M9 4h13v16H9l-7-8z M12 9l6 6 M18 9l-6 6",
  };

  const SAVED_KEY = "adb-remote.saved";

  let active = $state<string | null>(null);
  let adbDevices = $state<Device[]>([]);
  type Mode = "auto" | "tv" | "adb";
  let mode = $state<Mode>("auto");
  let modeChosen = $state(false);
  let tv = $state.raw<Tv | null>(null);
  let tvSerial = $state("");
  let pin = $state("");
  let answer = $state<((pin: string) => void) | null>(null);
  let usingAdb = $state(false);
  const devices = $derived(tv ? [
    {serial: tvSerial, state: "device", model: "Remote v2"},
    ...adbDevices.filter(d => d.serial !== tvSerial)
  ] : adbDevices);
  const remote = $derived(active === tvSerial ? tv : null);
  const adbReady = $derived(adbDevices.some(d => d.serial === active && d.state === "device"));

  let configuredMode = $state<Mode | null>(null);

  function savedMode(addr: string): Mode | null {
    const value = localStorage.getItem("mode:" + addr.split(":")[0]);
    return value === "tv" || value === "adb" || value === "auto" ? value : null;
  }

  function preference(addr: string): Mode {
    return savedMode(addr) ?? "auto";
  }

  function selectDevice(serial: string | null) {
    active = serial;
    configuredMode = serial ? savedMode(serial) : null;
    mode = configuredMode ?? (serial ? (serial === tvSerial ? "tv" : "adb") : "auto");
    modeChosen = false;
  }

  function askPin() {
    pin = "";
    showDevices = true;
    return new Promise<string>(resolve => answer = resolve);
  }

  function finishPin(value: string) {
    answer?.(value);
    answer = null;
    pin = "";
  }

  async function closeTv() {
    holdEnd();
    const old = tv;
    tv = null;
    tvSerial = "";
    if (old) await old.close();
  }

  async function enableAdb(serial: string) {
    usingAdb = true;
    try {
      await invoke("connect", {address: serial});
      await refresh();
    } finally {
      usingAdb = false;
    }
  }

  async function openTv(serial: string, method: Mode, retry = false, pairAgain = false) {
    const host = serial.split(":")[0];
    const client = new Tv(host);
    try {
      await client.connect(retry ? undefined : askPin, pairAgain);
    } catch (e) {
      await client.close();
      throw e;
    }
    localStorage.setItem("last-tv", serial);
    tvSerial = serial;
    tv = client;
    selectDevice(serial);
    client.listen().catch(async (reason) => {
      if (tv !== client) return;
      const selected = active === serial;
      await closeTv();
      if (!selected || connecting) return;
      connecting = true;
      error = "Remote v2 disconnected. Reconnecting…";
      try {
        await openTv(serial, method, true);
        error = "";
      } catch (e) {
        error = String(e || reason);
        if (method === "auto") {
          try {
            if (!adbDevices.some(d => d.serial === serial && d.state === "device")) await enableAdb(serial);
            selectDevice(serial);
            error = "";
          } catch (failure) { error += " · ADB: " + String(failure); }
        }
      } finally {
        connecting = false;
        await refresh();
      }
    });
  }
  let address = $state("");
  let saved = $state<string[]>([]);
  let connecting = $state(false);
  let error = $state("");
  /** adb itself is unavailable; set and cleared by the device poll. */
  let adbError = $state("");
  let refreshRun = 0;
  let refreshing = false;
  let text = $state("");
  let debugDialog: HTMLDialogElement;
  let showDevices = $state(true);

  const TABS = [
    ["remote", "Remote"],
    ["apps", "Apps"],
    ["console", "Console"],
    ["tools", "Tools"],
  ] as const;
  type TabId = (typeof TABS)[number][0];
  let tab = $state<TabId>("remote");
  /** Tabs are created on first visit and then kept, so the console output
   *  and loaded lists survive switching tabs. */
  let visited = $state({ apps: false, console: false, tools: false });

  function openTab(id: TabId) {
    tab = id;
    if (id !== "remote") visited[id] = true;
  }

  // ---------- favorite apps (buttons on the remote) ----------

  const favoriteKey = $derived(android ? `adb-remote.favApps.${active}` : "adb-remote.favApps");
  let favorites = $state<string[]>([]);

  $effect(() => {
    try {
      const list: unknown = JSON.parse(localStorage.getItem(favoriteKey) ?? "[]");
      favorites = Array.isArray(list) ? list.filter((a) => typeof a === "string") : [];
    } catch {
      favorites = [];
    }
  });

  function toggleFavorite(pkg: string) {
    favorites = favorites.includes(pkg) ? favorites.filter((f) => f !== pkg) : [...favorites, pkg];
    try {
      localStorage.setItem(favoriteKey, JSON.stringify(favorites));
    } catch {}
  }

  const GENERIC_PARTS = new Set([
    "tv", "app", "apps", "android", "androidtv", "atv", "player", "launcher", "leanback",
    "beta", "stable", "free", "pro", "mobile", "client", "main",
  ]);

  /** Short button label from a package name: its last meaningful part. */
  function appLabel(pkg: string) {
    const parts = pkg.split(".");
    for (let i = parts.length - 1; i > 0; i--) {
      if (!GENERIC_PARTS.has(parts[i].toLowerCase())) return parts[i];
    }
    return parts[parts.length - 1];
  }

  async function launchFavorite(pkg: string) {
    if (!active) return;
    try {
      await invoke("launch_app", { serial: active, package: pkg });
    } catch (e) {
      error = String(e);
    }
  }

  const activeDevice = $derived(devices.find((d) => d.serial === active && d.state === "device"));
  const ready = $derived(!!activeDevice);

  function stateLabel(s: string) {
    if (s === "device") return "connected";
    if (s === "unauthorized") return "confirm on the TV screen";
    if (s === "offline") return "offline";
    return s;
  }

  function loadSaved() {
    try {
      const list: unknown = JSON.parse(localStorage.getItem(SAVED_KEY) ?? "[]");
      saved = Array.isArray(list) ? list.filter((a) => typeof a === "string") : [];
    } catch {
      saved = [];
    }
  }

  function remember(addr: string) {
    saved = [addr, ...saved.filter((a) => a !== addr)].slice(0, 8);
    try {
      localStorage.setItem(SAVED_KEY, JSON.stringify(saved));
    } catch {}
  }

  function forget(addr: string) {
    localStorage.removeItem("mode:" + addr.split(":")[0]);
    if (active && active.split(":")[0] === addr.split(":")[0]) configuredMode = null;
    localStorage.removeItem("tv-key:" + addr.split(":")[0]);
    saved = saved.filter((a) => a !== addr);
    try {
      localStorage.setItem(SAVED_KEY, JSON.stringify(saved));
    } catch {}
  }

  async function refresh() {
    const run = ++refreshRun;
    refreshing = true;
    try {
      const list = await invoke<Device[]>("list_devices");
      if (run !== refreshRun) return;
      adbDevices = list;
      adbError = "";
      if (!devices.some((d) => d.serial === active && d.state === "device")) {
        const next = devices.find((d) => d.state === "device")?.serial ?? null;
        if (next !== active) selectDevice(next);
      }
    } catch (e) {
      if (run === refreshRun) adbError = String(e);
    } finally {
      if (run === refreshRun) refreshing = false;
    }
  }

  function isNetworkAddress(addr: string) {
    return /^([0-9]{1,3}\.){3}[0-9]{1,3}(:[0-9]{1,5})?$/.test(addr);
  }

  async function connect(addr: string, method = mode, pairAgain = false) {
    if (connecting || usingAdb || !addr.trim()) return;
    connecting = true;
    error = "";
    try {
      addr = addr.trim();
      const host = addr.split(":")[0];
      if (method !== "adb" && !isNetworkAddress(addr)) {
        if (method === "tv") throw Error("Enter the TV IPv4 address");
        method = "adb";
      }
      localStorage.removeItem("last-tv");
      mode = method;
      modeChosen = false;
      localStorage.setItem("mode:" + host, method);
      if (active?.split(":")[0] === host) configuredMode = method;
      await closeTv();
      if (method !== "adb") {
        const serial = addr.includes(":") ? addr : addr + ":5555";
        try {
          await openTv(serial, method, false, pairAgain);
          remember(serial);
          address = "";
          showDevices = false;
          return;
        } catch (e) {
          if (e instanceof DOMException && e.name === "AbortError") {
            await refresh();
            return;
          }
          if (method === "tv" || pairAgain || e instanceof RangeError) throw e;
          error = "Remote v2: " + String(e);
        }
      }
      usingAdb = true;
      const serial = await invoke<string>("connect", { address: addr });
      error = "";
      remember(serial);
      address = "";
      await refresh();
      if (devices.some((d) => d.serial === serial && d.state === "device")) {
        selectDevice(serial);
        showDevices = false;
        if (android) return;
        // Already mirroring another device: switch instead of closing the view.
        if (mirroring) await stopMirror(true);
        startMirror();
      }
    } catch (e) {
      error = error ? error + " · ADB: " + String(e) : String(e);
      await refresh();
    } finally {
      connecting = false;
      usingAdb = false;
    }
  }

  async function disconnect(serial: string) {
    try {
      if (serial === localStorage.getItem("last-tv")) localStorage.removeItem("last-tv");
      if (serial === tvSerial) await closeTv();
      if (adbDevices.some(d => d.serial === serial)) await invoke("disconnect", { serial });
    } catch (e) {
      error = String(e);
    }
    await refresh();
  }

  let sentKey = $state<number | null>(null);
  let feedbackTimer: ReturnType<typeof setTimeout>;

  async function press(keycode: number, longpress = false) {
    if (!active) return;
    try {
      if (android) {
        sentKey = keycode;
        clearTimeout(feedbackTimer);
        feedbackTimer = setTimeout(() => (sentKey = null), 160);
      }
      if (remote) return await remote.key(keycode);
      await invoke("send_key", { serial: active, keycode, longpress });
    } catch (e) {
      if (android) await refresh();
      error = String(e);
    }
  }

  const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
  let holdToken = 0;

  /** Press with repeat while held. The next command is sent only after the
   *  previous one finishes, so no queue builds up. */
  /** Key currently held down through the scrcpy control channel. */
  let heldKey: { serial: string; keycode: number } | null = null;

  let tvHeld: {client: Tv; code: number} | null = null;
  function releaseHeld() {
    if (tvHeld) {
      tvHeld.client.key(tvHeld.code, 2).catch(e => error = String(e));
      tvHeld = null;
    }
    if (!heldKey) return;
    sendInput("key_event", { serial: heldKey.serial, keycode: heldKey.keycode, action: 1, repeat: 0 });
    heldKey = null;
  }

  function holdStart(keycode: number, repeat: boolean) {
    if (!ready) return;
    releaseHeld();
    const target = active;
    const token = ++holdToken;
    if (remote) {
      tvHeld = {client:remote, code:keycode};
      remote.key(keycode, 1).catch(e => error = String(e));
      return;
    }
    if (!android && mirroring && hasPicture && mirrorSerial && mirrorSerial === active) {
      // Screen view is on: send a real key-down now and key-up on release, with
      // repeat events in between like a hardware remote, so long presses work.
      const serial = mirrorSerial;
      heldKey = { serial, keycode };
      sendInput("key_event", { serial, keycode, action: 0, repeat: 0 });
      (async () => {
        await sleep(400);
        for (let n = 1; token === holdToken; n++) {
          sendInput("key_event", { serial, keycode, action: 0, repeat: n });
          await sleep(50);
        }
      })();
      return;
    }
    (async () => {
      // A WebView can lose the release event when Android interrupts a gesture.
      const deadline = android ? Date.now() + 5000 : Infinity;
      await press(keycode);
      if (!repeat) return;
      await sleep(350);
      while (token === holdToken && target === active && Date.now() < deadline) {
        await press(keycode);
        await sleep(60);
      }
    })();
  }

  function startTouch(e: TouchEvent, code: number, repeat: boolean) {
    if (!android || e.touches.length !== 1) return;
    // WebView can retarget near misses to the nearest button.
    const touch = e.touches[0];
    const button = e.currentTarget as HTMLButtonElement;
    if (button.contains(document.elementFromPoint(touch.clientX, touch.clientY))) holdStart(code, repeat);
  }

  function startPointer(e: PointerEvent, code: number, repeat: boolean) {
    if (android) {
      if (e.pointerType === "touch" || !e.isPrimary || e.button !== 0) return;
      (e.currentTarget as HTMLButtonElement).setPointerCapture(e.pointerId);
    }
    holdStart(code, repeat);
  }

  function checkPointer(e: PointerEvent) {
    if (!android || !e.isPrimary || !e.buttons) return;
    // Captured touch events keep targeting the original button even outside it.
    const button = e.currentTarget as HTMLButtonElement;
    if (!button.contains(document.elementFromPoint(e.clientX, e.clientY))) holdEnd();
  }

  function holdEnd() {
    holdToken++;
    releaseHeld();
  }

  async function sendText() {
    if (!active || !text) return;
    const sent = text;
    const serial = active;
    try {
      if (remote) await remote.text(sent);
      else await invoke("send_text", { serial, text: sent });
      if (text === sent && active === serial) text = "";
    } catch (e) {
      if (android) await refresh();
      error = String(e);
    }
  }

  // ---------- screen view (scrcpy) ----------

  const QUALITY = {
    low: { label: "Low (remote)", maxSize: 960, bitRate: 1_500_000, maxFps: 20 },
    normal: { label: "Normal", maxSize: 1280, bitRate: 4_000_000, maxFps: 30 },
    high: { label: "High (local network)", maxSize: 1920, bitRate: 8_000_000, maxFps: 60 },
  } as const;
  type QualityKey = keyof typeof QUALITY;
  const QUALITY_KEY = "adb-remote.quality";

  let quality = $state<QualityKey>("low");

  function loadQuality() {
    try {
      const q = localStorage.getItem(QUALITY_KEY);
      if (q && q in QUALITY) quality = q as QualityKey;
    } catch {}
  }

  async function setQuality(q: string) {
    if (!(q in QUALITY) || q === quality) return;
    quality = q as QualityKey;
    try {
      localStorage.setItem(QUALITY_KEY, quality);
    } catch {}
    // A new quality is applied by restarting the mirror.
    if (mirroring && !mirrorBusy) {
      await stopMirror(true);
      await startMirror();
    }
  }

  const MSG = { session: 0, config: 1, key: 2, delta: 3, ended: 255 } as const;

  let mirroring = $state(false);
  let mirrorBusy = $state(false);
  let hasPicture = $state(false);
  let canvas = $state<HTMLCanvasElement | null>(null);
  let mirrorSerial: string | null = null;
  let mirrorRun = 0;
  let decoder: VideoDecoder | null = null;
  let waitingKey = true;
  let pointerDown = false;

  async function resizeWindow(width: number) {
    try {
      const win = getCurrentWindow();
      const size = (await win.innerSize()).toLogical(await win.scaleFactor());
      await win.setSize(new LogicalSize(width, Math.max(size.height, 640)));
    } catch {}
  }

  function closeDecoder() {
    try {
      if (decoder && decoder.state !== "closed") decoder.close();
    } catch {}
    decoder = null;
    waitingKey = true;
  }

  function configureDecoder(codec: string, run: number) {
    closeDecoder();
    if (typeof VideoDecoder === "undefined") {
      error = "This system version does not support video decoding (WebCodecs)";
      stopMirror();
      return;
    }
    let lastPaint = -Infinity;
    decoder = new VideoDecoder({
      output: (frame) => {
        // Decode all reference frames, but skip painting while behind.
        const now = performance.now();
        if (run === mirrorRun && canvas && decoder && (decoder.decodeQueueSize <= 2 || now - lastPaint >= 100)) {
          lastPaint = now;
          if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
            canvas.width = frame.displayWidth;
            canvas.height = frame.displayHeight;
          }
          canvas.getContext("2d")?.drawImage(frame, 0, 0);
          hasPicture = true;
        }
        frame.close();
      },
      error: (e) => {
        if (run !== mirrorRun) return;
        error = "Video decoding error: " + e.message;
        stopMirror();
      },
    });
    decoder.configure({ codec, optimizeForLatency: true });
  }

  function onVideoMessage(raw: unknown, run: number) {
    if (run !== mirrorRun) return;
    const u8 = raw instanceof Uint8Array ? raw : raw instanceof ArrayBuffer ? new Uint8Array(raw) : new Uint8Array(raw as ArrayLike<number>);
    if (!u8.length) return;
    const type = u8[0];
    if (type === MSG.config) {
      configureDecoder(new TextDecoder().decode(u8.subarray(1)), run);
    } else if (type === MSG.key || type === MSG.delta) {
      if (!decoder || decoder.state !== "configured") return;
      if (type === MSG.delta && waitingKey) return;
      waitingKey = false;
      const pts = Number(new DataView(u8.buffer, u8.byteOffset, u8.byteLength).getBigUint64(1));
      try {
        decoder.decode(
          new EncodedVideoChunk({
            type: type === MSG.key ? "key" : "delta",
            timestamp: pts,
            data: u8.subarray(9),
          }),
        );
      } catch (e) {
        error = "Video decoding error: " + String(e);
        stopMirror();
      }
    } else if (type === MSG.ended) {
      const reason = new TextDecoder().decode(u8.subarray(1));
      if (reason) error = reason;
      stopMirror();
    }
  }

  async function toggleScreen() {
    if (mirroring) return stopMirror();
    const serial = active;
    if (!serial) return;
    if (!adbReady && remote) {
      error = "";
      try {
        await enableAdb(serial);
        if (active !== serial) return;
        if (!adbReady) throw Error(adbError || "ADB unavailable");
      } catch (e) {
        error = "Screen requires ADB. Enable network debugging and allow access on the TV. " + String(e);
        return;
      }
    }
    await startMirror();
  }

  async function startMirror() {
    if (!active || mirrorBusy || mirroring) return;
    const serial = active;
    const run = ++mirrorRun;
    mirrorBusy = true;
    mirroring = true;
    hasPicture = false;
    mirrorSerial = serial;
    error = "";
    try {
      if (android) {
        showDevices = false;
        await invoke("start_mirror", { serial, run });
        return;
      }
      await resizeWindow(1180);
      const channel = new Channel<unknown>();
      channel.onmessage = (m) => onVideoMessage(m, run);
      const q = QUALITY[quality];
      await invoke("start_mirror", {
        serial,
        maxSize: q.maxSize,
        bitRate: q.bitRate,
        maxFps: q.maxFps,
        onData: channel,
      });
      // Stopped while starting: the backend registered the mirror after our
      // stop request, so stop it again.
      if (run !== mirrorRun) await invoke("stop_mirror", { serial }).catch(() => {});
    } catch (e) {
      if (run === mirrorRun) {
        error = String(e);
        await stopMirror();
      }
    } finally {
      mirrorBusy = false;
    }
  }

  async function stopMirror(keepWindow = false) {
    if (!mirroring) return;
    holdEnd();
    cancelAnimationFrame(moveFrame);
    mirrorRun++;
    mirroring = false;
    hasPicture = false;
    pointerDown = false;
    closeDecoder();
    const serial = mirrorSerial;
    mirrorSerial = null;
    if (serial) {
      try {
        await inputChain;
        await invoke("stop_mirror", { serial });
      } catch (e) {
        error = String(e);
      }
    }
    if (!android && !keepWindow) await resizeWindow(380);
  }

  $effect(() => {
    // Device gone or another one selected: stop mirroring.
    if (mirroring && !mirrorBusy && (!adbReady || active !== mirrorSerial)) stopMirror();
  });

  /** Touch and scroll events are sent strictly one after another, so a
   *  release can never overtake its press. */
  let inputChain: Promise<unknown> = Promise.resolve();
  function sendInput(cmd: string, args: Record<string, unknown>) {
    const run = mirrorRun;
    inputChain = inputChain.then(async () => {
      // Let pending releases reach the old session before closing it.
      if (run !== mirrorRun && args.action !== 1) return;
      const sent = await invoke<boolean>(cmd, args);
      if (!sent) throw new Error("The control channel was interrupted");
    }).catch((e) => {
      if (run !== mirrorRun) return;
      error = String(e);
      stopMirror();
    });
  }

  function touch(e: PointerEvent, action: number) {
    if (!canvas || !mirrorSerial || !hasPicture) return;
    const r = canvas.getBoundingClientRect();
    if (!r.width || !r.height) return;
    const clamp = (v: number, max: number) => Math.max(0, Math.min(max - 1, Math.round(v)));
    sendInput("mirror_touch", {
      serial: mirrorSerial,
      action,
      x: clamp(((e.clientX - r.left) / r.width) * canvas.width, canvas.width),
      y: clamp(((e.clientY - r.top) / r.height) * canvas.height, canvas.height),
      width: canvas.width,
      height: canvas.height,
    });
  }

  function onScreenDown(e: PointerEvent) {
    if (e.button !== 0) return;
    pointerDown = true;
    (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    touch(e, 0);
  }

  let moveFrame = 0;
  function onScreenMove(e: PointerEvent) {
    if (!pointerDown) return;
    cancelAnimationFrame(moveFrame);
    moveFrame = requestAnimationFrame(() => touch(e, 2));
  }

  function onScreenUp(e: PointerEvent) {
    if (!pointerDown) return;
    cancelAnimationFrame(moveFrame);
    pointerDown = false;
    touch(e, 1);
  }

  function onScreenWheel(e: WheelEvent) {
    if (!canvas || !mirrorSerial || !hasPicture) return;
    e.preventDefault();
    const r = canvas.getBoundingClientRect();
    const step = (d: number) => Math.max(-4, Math.min(4, -d / 40));
    sendInput("mirror_scroll", {
      serial: mirrorSerial,
      x: Math.round(((e.clientX - r.left) / r.width) * canvas.width),
      y: Math.round(((e.clientY - r.top) / r.height) * canvas.height),
      width: canvas.width,
      height: canvas.height,
      dx: step(e.deltaX),
      dy: step(e.deltaY),
    });
  }

  function isTyping(e: KeyboardEvent) {
    const t = e.target as HTMLElement | null;
    return !!t && (t.tagName === "SELECT" || t.tagName === "INPUT" || t.tagName === "TEXTAREA");
  }

  function onKeyDown(e: KeyboardEvent) {
    if (debugDialog?.open || isTyping(e) || e.metaKey || e.ctrlKey || e.altKey) return;
    const map = keyFor(e);
    if (!map) return;
    e.preventDefault();
    if (e.repeat) return;
    holdStart(map[0], map[1]);
  }

  function onKeyUp(e: KeyboardEvent) {
    if (keyFor(e)) holdEnd();
  }

  onMount(() => () => { void closeTv(); });

  async function restoreRemote() {
    const serial = localStorage.getItem("last-tv");
    if (!serial || !saved.includes(serial) || preference(serial) === "adb") return;
    connecting = true;
    try {
      await openTv(serial, preference(serial), true);
    } catch {
      // Keep the device picker available if the TV is asleep or unreachable.
    } finally {
      connecting = false;
    }
  }

  onMount(() => {
    loadSaved();
    void restoreRemote();
    if (android) {
      refresh();
      const video = (event: Event) => {
        const { run, bytes } = (event as CustomEvent<{ run: number; bytes: Uint8Array }>).detail;
        onVideoMessage(bytes, run);
      };
      const stopHidden = () => { if (document.hidden) stopMirror(); };
      window.addEventListener("android-video", video);
      document.addEventListener("visibilitychange", stopHidden);
      const events = ["pointerup", "pointercancel", "lostpointercapture", "touchend", "touchcancel", "visibilitychange"];
      for (const event of events) document.addEventListener(event, holdEnd, true);
      return () => {
        holdEnd();
        window.removeEventListener("android-video", video);
        document.removeEventListener("visibilitychange", stopHidden);
        clearTimeout(feedbackTimer);
        for (const event of events) document.removeEventListener(event, holdEnd, true);
      };
    }
    loadQuality();
    // After a page reload the backend may still be streaming to nobody.
    invoke("stop_all_mirrors").catch(() => {});
    refresh();
    const timer = setInterval(() => { if (!refreshing) refresh(); }, 3000);
    return () => clearInterval(timer);
  });
</script>

<svelte:window onkeydown={onKeyDown} onkeyup={onKeyUp} onblur={holdEnd} />

{#snippet key(label: string, code: number, opts: { repeat?: boolean; cls?: string; title?: string } = {})}
  <button
    class="key {opts.cls ?? ''}"
    title={opts.title}
    aria-label={opts.title ?? label}
    disabled={!ready}
    class:sent={sentKey === code}
    ontouchstart={(e) => startTouch(e, code, opts.repeat ?? false)}
    onpointermove={checkPointer}
    onpointerdown={(e) => startPointer(e, code, opts.repeat ?? false)}
    onpointerup={holdEnd}
    onpointerleave={holdEnd}
    onpointercancel={holdEnd}
  >
    {#if android && icons[code]}
      <svg width="23" height="23" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d={icons[code]} />
      </svg>
    {:else}
      {label}
    {/if}
  </button>
{/snippet}

<div class="app" class:wide={mirroring && !android} class:streaming={mirroring && android}>
{#if mirroring}
  <section class="screen">
    <canvas
      bind:this={canvas}
      class:hidden={!hasPicture}
      onpointerdown={onScreenDown}
      onpointermove={onScreenMove}
      onpointerup={onScreenUp}
      onpointercancel={onScreenUp}
      onwheel={onScreenWheel}
    ></canvas>
    {#if !hasPicture}
      <p class="wait">Starting screen mirroring…</p>
    {/if}
  </section>
{/if}
<main class:android class:expanded={showDevices}>
  <header>
    <button class="status" onclick={() => (showDevices = !showDevices)}>
      <span class="dot" class:on={ready}></span>
      <span class="name">
        {#if activeDevice}
          {remote ? "Remote v2 · " + remote.host : "ADB · " + (activeDevice.model ?? activeDevice.serial)}
        {:else}
          Not connected
        {/if}
      </span>
      <span class="chev">{showDevices ? "▴" : "▾"}</span>
    </button>
    <button
      class="view"
      class:on={mirroring}
      disabled={(!adbReady && !remote) || mirrorBusy || connecting || usingAdb}
      title={mirroring ? "Turn off screen view" : "Show the device screen"}
      onclick={toggleScreen}
    >{android && mirroring ? "Stop" : usingAdb && remote ? "ADB…" : "Screen"}</button>
    {@render key("⏻", KEY.power, { cls: "power", title: "Power" })}
  </header>

  <Updates expanded={showDevices} onDebug={() => debugDialog.showModal()} />
  <dialog bind:this={debugDialog} aria-labelledby="debug-title">
    <h3 id="debug-title">Connection diagnostics</h3>
    <dl>
      <dt>Active protocol</dt>
      <dd>{remote ? "Android TV Remote v2" : adbReady ? "ADB" : "Disconnected"}</dd>
      <dt>Device</dt><dd>{adbDevices.find(d => d.serial === active)?.model ?? remote?.host ?? active ?? "—"}</dd>
      <dt>Serial / address</dt><dd>{active ?? "—"}</dd>
      <dt>Saved mode</dt><dd>{configuredMode === "auto" ? "Auto" : configuredMode === "tv" ? "Remote v2" : configuredMode === "adb" ? "ADB" : "Not set"}</dd>
      <dt>Screen</dt><dd>{mirroring ? (hasPicture ? "Streaming" : "Waiting for video") : "Off"}</dd>
      {#if connecting}<dt>Connection</dt><dd>Connecting…</dd>{/if}
      {#if error}<dt>Error</dt><dd>{error}</dd>{/if}
      {#if adbError}<dt>ADB error</dt><dd>{adbError}</dd>{/if}
    </dl>
    <strong>ADB devices ({adbDevices.length})</strong>
    {#each adbDevices as device}
      <p>{device.model ?? "Android"} · {stateLabel(device.state)}<br />{device.serial}</p>
    {/each}
    <form method="dialog"><button class="primary">Close</button></form>
  </dialog>
  {#if showDevices}
    <section class="panel">
      <label class="quality">
        <span>Control</span>
        <select bind:value={mode} onchange={() => modeChosen = true} disabled={connecting}>
          <option value="auto">Auto · Remote v2 → ADB</option>
          <option value="tv">Android TV Remote v2</option>
          <option value="adb">ADB (classic)</option>
        </select>
      </label>
      {#if modeChosen && active && isNetworkAddress(active) && !address.trim()}
        <button class="primary" disabled={connecting || usingAdb} onclick={() => active && connect(active, mode)}>
          Apply to {active.split(":")[0]}
        </button>
      {/if}
      {#if answer}
        <form onsubmit={(e) => { e.preventDefault(); finishPin(pin); }}>
          <input bind:value={pin} placeholder="6-digit TV code" maxlength="6" pattern={"[a-fA-F0-9]{6}"} required autocomplete="off" />
          <button class="primary">Pair</button>
          <button type="button" onclick={() => finishPin("")}>Cancel</button>
        </form>
      {/if}
      {#if remote && !adbReady}
        <button disabled={usingAdb || connecting} onclick={() => enableAdb(tvSerial).catch(e => error = String(e))}>Connect ADB for screen &amp; tools</button>
      {/if}
      {#if android && usingAdb}<span>Allow debugging on the TV</span>{/if}
      <form
        onsubmit={(e) => {
          e.preventDefault();
          connect(address);
        }}
      >
        <input
          bind:value={address}
          disabled={connecting}
          oninput={(e) => {
            const value = e.currentTarget.value.trim();
            if (!modeChosen) mode = preference(value);
          }}
          placeholder="Device IP, e.g. 192.168.1.50"
          autocomplete="off"
          spellcheck="false"
        />
        <button class="primary" disabled={connecting || !address.trim()}>
          {connecting ? "…" : "Connect"}
        </button>
      </form>

      {#if address && mode !== "adb" && saved.some(a => a.split(":")[0] === address.trim().split(":")[0])}
        <button disabled={connecting} onclick={() => {
          connect(address, mode, true);
        }}>Pair again</button>
      {/if}
      {#if !android}
        <label class="quality">
          <span>Screen quality</span>
          <select value={quality} onchange={(e) => setQuality(e.currentTarget.value)} disabled={mirrorBusy}>
            {#each Object.entries(QUALITY) as [k, q] (k)}
              <option value={k}>{q.label} · up to {q.maxSize} px · {q.bitRate / 1_000_000} Mbps · {q.maxFps} fps</option>
            {/each}
          </select>
        </label>
      {/if}

      {#each devices as d (d.serial)}
        <div class="row" class:sel={d.serial === active}>
          <button class="pick" disabled={d.state !== "device" || connecting || usingAdb} onclick={() => {
            if (modeChosen && isNetworkAddress(d.serial)) connect(d.serial, mode);
            else selectDevice(d.serial);
          }}>
            <strong>{d.model ?? d.serial}</strong>
            <small>{d.model ? d.serial + " · " : ""}{stateLabel(d.state)}</small>
          </button>
          {#if d.serial.includes(":")}
            <button class="x" title="Disconnect" onclick={() => disconnect(d.serial)}>✕</button>
          {/if}
        </div>
      {/each}

      {#if saved.some((a) => !devices.some((d) => d.serial === a))}
        <div class="saved">
          {#each saved.filter((a) => !devices.some((d) => d.serial === a)) as a (a)}
            <span class="chip">
              <button onclick={() => connect(a, modeChosen ? mode : preference(a))} disabled={connecting}>{a.replace(/:5555$/, "")}</button>
              <button class="x" title="Forget" onclick={() => forget(a)}>✕</button>
            </span>
          {/each}
        </div>
      {/if}
    </section>
  {/if}

  {#if adbError && !remote}
    <div class="error">{adbError}</div>
  {/if}
  {#if error}
    <button class="error" onclick={() => (error = "")} title="Dismiss">{error}</button>
  {/if}

  <nav class="tabs">
    {#each TABS as [id, label] (id)}
      <button class:on={tab === id} onclick={() => openTab(id)}>{label}</button>
    {/each}
  </nav>

  {#if tab === "remote"}
  <section class="remote" class:withFavorites={favorites.length > 0} class:off={!ready}>
    <div class="dpad">
      {@render key("▲", KEY.up, { repeat: true, cls: "up", title: "Up" })}
      {@render key("◀", KEY.left, { repeat: true, cls: "left", title: "Left" })}
      {@render key("OK", KEY.ok, { cls: "ok" })}
      {@render key("▶", KEY.right, { repeat: true, cls: "right", title: "Right" })}
      {@render key("▼", KEY.down, { repeat: true, cls: "down", title: "Down" })}
    </div>

    <div class="grid three">
      {@render key("↩", KEY.back, { title: "Back" })}
      {@render key("⌂", KEY.home, { title: "Home" })}
      {@render key("☰", KEY.menu, { title: "Menu" })}
    </div>

    <div class="grid three">
      {@render key("−", KEY.volDown, { repeat: true, title: "Volume down" })}
      {@render key("Mute", KEY.mute, { cls: "small" })}
      {@render key("+", KEY.volUp, { repeat: true, title: "Volume up" })}
    </div>

    <div class="grid five">
      {@render key("⏮︎", KEY.prev, { title: "Previous" })}
      {@render key("⏪︎", KEY.rewind, { repeat: true, title: "Rewind" })}
      {@render key("⏯︎", KEY.playPause, { title: "Play / pause" })}
      {@render key("⏩︎", KEY.forward, { repeat: true, title: "Fast forward" })}
      {@render key("⏭︎", KEY.next, { title: "Next" })}
    </div>

    {#if favorites.length}
      <div class="favs">
        {#each favorites as pkg (pkg)}
          <button disabled={!adbReady} title={pkg} onclick={() => launchFavorite(pkg)}>{appLabel(pkg)}</button>
        {/each}
      </div>
    {/if}

    <form
      class="text"
      onsubmit={(e) => {
        e.preventDefault();
        sendText();
      }}
    >
      <input bind:value={text} placeholder={remote || (!android && mirroring) ? "Text" : "Text (Latin only)"} disabled={!ready} autocomplete="off" spellcheck="false" />
      <button class="primary" disabled={!ready || !text}>Send</button>
    </form>
    <div class="grid three">
      {@render key("⌫", KEY.del, { repeat: true, title: "Delete" })}
      {@render key("Enter", KEY.enter, { cls: "small" })}
      {@render key("Settings", KEY.settings, { cls: "small" })}
    </div>
  </section>

  {#if !android}
    <footer>Keyboard: arrows · Enter = OK · Esc = back · Space = pause · +/− volume · M = mute</footer>
  {/if}
  {/if}
  {#if visited.apps}
    <div class="pane" class:gone={tab !== "apps"}>
      <Apps active={tab === "apps"} serial={active} ready={adbReady} {favorites} onToggleFavorite={toggleFavorite} />
    </div>
  {/if}
  {#if visited.console}
    <div class="pane" class:gone={tab !== "console"}>
      <Console serial={active} ready={adbReady} />
    </div>
  {/if}
  {#if visited.tools}
    <div class="pane" class:gone={tab !== "tools"}>
      <Tools onReboot={refresh} serial={active} ready={adbReady} onKey={(code) => press(code)} />
    </div>
  {/if}
</main>
</div>

<style>
  dialog {
    width: min(360px, 80vw);
    background: #17181d;
    color: inherit;
    border: 1px solid #30323b;
    border-radius: 14px;
    overflow-wrap: anywhere;
    -webkit-user-select: text;
    user-select: text;
  }
  dialog::backdrop { background: #0009; }
  dialog h3 { margin: 0; }
  dialog dl { display: grid; grid-template-columns: auto 1fr; gap: 8px 14px; }
  dialog dt { color: #adb0bc; }
  dialog dd { margin: 0; }
  dialog form { margin-top: 16px; justify-content: flex-end; }

  :global(html) {
    color-scheme: dark;
  }
  :global(body) {
    margin: 0;
    background: #101114;
    color: #e9eaee;
    font: 14px/1.4 -apple-system, "Segoe UI", system-ui, sans-serif;
    user-select: none;
    -webkit-user-select: none;
    cursor: default;
  }
  .app.wide {
    display: flex;
    height: 100vh;
  }
  .app.wide main {
    width: 360px;
    flex: none;
    margin: 0;
    min-height: 0;
    overflow-y: auto;
  }
  .screen {
    flex: 1;
    min-width: 0;
    background: #000;
    display: flex;
    align-items: center;
    justify-content: center;
    position: relative;
  }
  .screen canvas {
    max-width: 100%;
    max-height: 100vh;
    touch-action: none;
    cursor: pointer;
  }
  .screen canvas.hidden {
    visibility: hidden;
    position: absolute;
  }
  .streaming .screen {
    height: min(56.25vw, 35vh);
  }
  .streaming canvas {
    pointer-events: none;
    max-height: 100%;
  }
  .streaming main.android {
    min-height: calc(100vh - min(56.25vw, 35vh));
    padding-block: 6px;
    gap: 5px;
  }
  .streaming .android .dpad {
    width: clamp(156px, 21vh, 224px);
  }
  @media (orientation: landscape) {
    .streaming {
      display: grid;
      grid-template-columns: 1fr min(39vw, 360px);
    }
    .streaming .screen, .streaming main.android {
      height: 100vh;
      min-height: 0;
      overflow-y: auto;
    }
    .streaming main.android {
      width: 100%;
    }
  }
  .wait {
    opacity: 0.6;
  }
  .view {
    flex: none;
    background: #1b1d22;
    border-radius: 12px;
    padding: 0 12px;
    min-height: 44px;
    font-weight: 600;
  }
  .view.on {
    background: #3d6fe8;
  }
  .view:disabled {
    opacity: 0.4;
  }
  main {
    max-width: 360px;
    margin: 0 auto;
    padding: 14px 16px 10px;
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-height: 100vh;
    box-sizing: border-box;
  }
  button {
    font: inherit;
    color: inherit;
    border: 0;
    background: none;
    cursor: pointer;
  }
  button:disabled {
    cursor: default;
  }
  input {
    flex: 1;
    min-width: 0;
    font: inherit;
    color: inherit;
    background: #1b1d22;
    border: 1px solid #2c2f37;
    border-radius: 10px;
    padding: 9px 12px;
    outline: none;
  }
  input:focus {
    border-color: #5b8cff;
  }

  header {
    display: flex;
    gap: 10px;
    align-items: center;
  }
  .status {
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: center;
    gap: 10px;
    background: #1b1d22;
    border-radius: 12px;
    padding: 10px 12px;
    text-align: left;
  }
  .name {
    flex: 1;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-weight: 600;
  }
  .chev {
    opacity: 0.5;
  }
  .dot {
    width: 9px;
    height: 9px;
    border-radius: 50%;
    background: #5a5d66;
    flex: none;
  }
  .dot.on {
    background: #3ddc84;
    box-shadow: 0 0 8px #3ddc8499;
  }

  .panel {
    background: #16181c;
    border: 1px solid #24272e;
    border-radius: 14px;
    padding: 10px;
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  form {
    display: flex;
    gap: 8px;
  }
  .primary {
    background: #3d6fe8;
    border-radius: 10px;
    padding: 0 14px;
    font-weight: 600;
    min-height: 38px;
  }
  .primary:disabled {
    opacity: 0.4;
  }
  .quality {
    display: flex;
    flex-direction: column;
    gap: 4px;
    font-size: 12px;
  }
  .quality span {
    opacity: 0.6;
  }
  .quality select {
    font: inherit;
    font-size: 13px;
    color: inherit;
    background: #1b1d22;
    border: 1px solid #2c2f37;
    border-radius: 10px;
    padding: 8px 10px;
    width: 100%;
  }
  .row {
    display: flex;
    align-items: center;
    border-radius: 10px;
    background: #1b1d22;
    border: 1px solid transparent;
  }
  .row.sel {
    border-color: #3d6fe8;
  }
  .pick {
    flex: 1;
    min-width: 0;
    text-align: left;
    padding: 8px 12px;
    display: flex;
    flex-direction: column;
  }
  .pick small {
    opacity: 0.6;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .x {
    opacity: 0.5;
    padding: 6px 10px;
  }
  .x:hover {
    opacity: 1;
  }
  .saved {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    background: #1b1d22;
    border-radius: 999px;
    padding-left: 10px;
    font-size: 13px;
  }
  .chip .x {
    padding: 5px 9px 5px 6px;
  }

  .error {
    background: #3a1c1f;
    border: 1px solid #6b2b31;
    color: #ffb4b9;
    border-radius: 10px;
    padding: 8px 12px;
    text-align: left;
    user-select: text;
    -webkit-user-select: text;
  }

  .remote {
    display: flex;
    flex-direction: column;
    gap: 12px;
    transition: opacity 0.2s;
  }
  .remote.off {
    opacity: 0.45;
  }
  .key {
    background: #23262d;
    border-radius: 14px;
    min-height: 48px;
    font-size: 20px;
    transition:
      background 0.08s,
      transform 0.08s;
    touch-action: none;
  }
  .key.small {
    font-size: 13px;
    font-weight: 600;
  }
  main:not(.android) .key:not(:disabled):hover {
    background: #2b2f38;
  }
  main:not(.android) .key:not(:disabled):active,
  .android .key.sent {
    background: #3d6fe8;
    transform: scale(0.96);
  }
  .power {
    width: 44px;
    min-height: 44px;
    border-radius: 12px;
    color: #ff6b6b;
    flex: none;
  }

  .dpad {
    width: 228px;
    height: 228px;
    margin: 4px auto;
    display: grid;
    grid-template: repeat(3, 1fr) / repeat(3, 1fr);
    gap: 6px;
    background: #16181c;
    border-radius: 50%;
    padding: 10px;
    box-sizing: border-box;
  }
  .dpad .key {
    font-size: 18px;
    min-height: 0;
    background: #23262d;
  }
  .up {
    grid-area: 1 / 2;
    border-radius: 34px 34px 12px 12px;
  }
  .left {
    grid-area: 2 / 1;
    border-radius: 34px 12px 12px 34px;
  }
  .right {
    grid-area: 2 / 3;
    border-radius: 12px 34px 34px 12px;
  }
  .down {
    grid-area: 3 / 2;
    border-radius: 12px 12px 34px 34px;
  }
  .dpad .ok {
    grid-area: 2 / 2;
    border-radius: 50%;
    font-size: 16px;
    font-weight: 700;
    background: #2f333c;
  }

  .grid {
    display: grid;
    gap: 8px;
  }
  .three {
    grid-template-columns: repeat(3, 1fr);
  }
  .five {
    grid-template-columns: repeat(5, 1fr);
  }
  .five .key {
    font-size: 17px;
  }

  main.android {
    max-width: 480px;
    padding: clamp(10px, 2vh, 20px) 16px;
    gap: clamp(8px, 1.6vh, 16px);
    font-size: 16px;
  }
  .android .status, .android .primary, .android .power {
    min-height: 48px;
  }
  .android .power {
    width: 48px;
  }
  .android .remote {
    flex: 1;
    display: grid;
    grid-template-rows: auto repeat(5, minmax(48px, 1fr));
    gap: inherit;
    max-height: 780px;
  }
  .android .dpad {
    width: min(76vw, clamp(176px, 36vh, 324px));
    height: auto;
    aspect-ratio: 1;
    margin: 0 auto;
  }
  .android.expanded .dpad {
    width: min(68vw, clamp(168px, 27vh, 260px));
  }
  .android .key {
    -webkit-tap-highlight-color: transparent;
    display: grid;
    place-items: center;
  }
  .android .key.sent {
    color: white;
  }
  .android .key.small {
    font-size: 15px;
  }
  .android .dpad .ok {
    font-size: 19px;
  }

  .tabs {
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    gap: 4px;
    background: #16181c;
    border-radius: 12px;
    padding: 4px;
  }
  .android .tabs button {
    min-height: 36px;
    padding-inline: 2px;
    font-size: 14px;
  }
  .android .remote.withFavorites {
    grid-template-rows: auto repeat(3, minmax(48px, 1fr)) auto repeat(2, minmax(48px, 1fr));
  }
  .android .remote.withFavorites .dpad {
    max-width: 26vh;
  }
  .android .pane {
    min-width: 0;
  }
  .tabs button {
    border-radius: 9px;
    padding: 7px 0;
    font-size: 13px;
    font-weight: 600;
    opacity: 0.6;
  }
  .tabs button.on {
    background: #2b2f38;
    opacity: 1;
  }
  .pane {
    flex: 1;
    min-height: 0;
    display: flex;
    flex-direction: column;
  }
  .pane.gone {
    display: none;
  }
  .favs {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }
  .android .favs {
    flex-wrap: nowrap;
    overflow-x: auto;
  }
  .android .favs button {
    flex-shrink: 0;
  }
  .favs button {
    background: #23262d;
    border-radius: 10px;
    padding: 8px 12px;
    font-size: 13px;
    font-weight: 600;
    max-width: 100%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .favs button:not(:disabled):hover {
    background: #2b2f38;
  }
  footer {
    margin-top: auto;
    font-size: 11px;
    opacity: 0.4;
    text-align: center;
  }
</style>
