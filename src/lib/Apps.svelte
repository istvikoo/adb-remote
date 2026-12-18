<script lang="ts">
  import { android, invoke } from "$lib/android";
  import { Channel } from "@tauri-apps/api/core";
  import { getCurrentWebview } from "@tauri-apps/api/webview";
  import { open } from "@tauri-apps/plugin-dialog";
  import { onMount } from "svelte";

  let {
    active,
    serial,
    ready,
    favorites,
    onToggleFavorite,
  }: {
    active: boolean;
    serial: string | null;
    ready: boolean;
    favorites: string[];
    onToggleFavorite: (pkg: string) => void;
  } = $props();

  let apps = $state<string[]>([]);
  let loading = $state(false);
  let showAll = $state(false);
  let filter = $state("");
  let message = $state("");
  let busy = $state<string | null>(null);
  let loadRun = 0;

  // Встановлення APK: черга файлів і поступ поточного.
  let installing = $state<{ name: string; index: number; count: number; sent: number; total: number } | null>(null);
  let notice = $state("");
  let dragOver = $state(false);

  const fileName = (p: string) => p.split(/[\\/]/).pop() ?? p;
  const mb = (b: number) => (b / 1048576).toFixed(1);

  const favoriteSet = $derived(new Set(favorites));
  const visible = $derived.by(() => {
    const f = filter.trim().toLowerCase();
    const list = f ? apps.filter((a) => a.toLowerCase().includes(f)) : apps;
    // Favorites first, then alphabetical (the backend already sorts).
    return [...list.filter((a) => favoriteSet.has(a)), ...list.filter((a) => !favoriteSet.has(a))];
  });

  async function load(target: string, all: boolean) {
    const run = ++loadRun;
    loading = true;
    message = "";
    try {
      const list = await invoke<string[]>("list_apps", { serial: target, all });
      if (run === loadRun) apps = list;
    } catch (e) {
      if (run === loadRun) {
        apps = [];
        message = String(e);
      }
    } finally {
      if (run === loadRun) loading = false;
    }
  }

  $effect(() => {
    if (ready && serial) {
      load(serial, showAll);
    } else {
      loadRun++;
      apps = [];
      loading = false;
    }
  });

  async function install(paths: string[]) {
    const target = serial;
    if (!target || !ready || installing) return;
    const apks = paths.filter((p) => p.toLowerCase().endsWith(".apk"));
    if (!apks.length) {
      message = "Choose an .apk file";
      return;
    }
    message = "";
    notice = "";
    const done: string[] = [];
    const failed: string[] = [];
    for (const [i, path] of apks.entries()) {
      const name = fileName(path);
      installing = { name, index: i + 1, count: apks.length, sent: 0, total: 0 };
      const progress = ([sent, total]: [number, number]) => {
        if (installing) installing = { ...installing, sent, total };
      };
      try {
        const onProgress = android ? progress : new Channel<[number, number]>(progress);
        await invoke("install_apk", { serial: target, path, onProgress });
        done.push(name);
      } catch (e) {
        failed.push(`${name}: ${e}`);
      }
    }
    installing = null;
    if (done.length) {
      notice = done.length === 1 ? `Installed ${done[0]}` : `Installed ${done.length} apps`;
      if (serial === target) load(target, showAll);
    }
    if (failed.length) message = failed.join("\n");
  }

  async function pickApk() {
    if (android) {
      try {
        const paths = await invoke<string[]>("pick_apk", { serial });
        if (paths.length) await install(paths);
      } catch (e) {
        message = String(e);
      }
      return;
    }
    const picked = await open({
      multiple: true,
      directory: false,
      filters: [{ name: "Android package", extensions: ["apk"] }],
    });
    if (picked) install(Array.isArray(picked) ? picked : [picked]);
  }

  onMount(() => {
    if (android) return;
    let unlisten: (() => void) | undefined;
    let disposed = false;
    getCurrentWebview()
      .onDragDropEvent((event) => {
        const p = event.payload;
        if (p.type === "enter") dragOver = active && ready && !installing && p.paths.some((x) => x.toLowerCase().endsWith(".apk"));
        else if (p.type === "leave") dragOver = false;
        else if (p.type === "drop") {
          const wanted = dragOver;
          dragOver = false;
          if (wanted && active) install(p.paths);
        }
      })
      .then((fn) => (disposed ? fn() : (unlisten = fn)));
    return () => {
      disposed = true;
      unlisten?.();
    };
  });

  async function act(cmd: "launch_app" | "stop_app", pkg: string) {
    if (!serial || busy) return;
    busy = pkg;
    message = "";
    try {
      await invoke(cmd, { serial, package: pkg });
    } catch (e) {
      message = String(e);
    } finally {
      busy = null;
    }
  }
</script>

<section class="apps" class:drop={dragOver}>
  <div class="bar">
    <input bind:value={filter} placeholder="Filter" autocomplete="off" spellcheck="false" />
    <button class="plain" disabled={!ready || loading} onclick={() => serial && load(serial, showAll)}>
      {loading ? "…" : "Refresh"}
    </button>
  </div>
  <div class="bar between">
    <label class="check">
      <input type="checkbox" bind:checked={showAll} disabled={!ready} />
      Show system apps
    </label>
    <button class="plain" disabled={!ready || installing !== null} onclick={pickApk}
      title={android ? "Select APK files" : "Or drop .apk files onto the window"}>
      Install APK…
    </button>
  </div>

  {#if installing}
    {@const pct = installing.total ? Math.round((installing.sent / installing.total) * 100) : 0}
    {@const uploaded = installing.total > 0 && installing.sent >= installing.total}
    <div class="progress">
      <div class="label">
        <span class="name" title={installing.name}>
          {installing.count > 1 ? `${installing.index}/${installing.count} · ` : ""}{installing.name}
        </span>
        <span>
          {#if uploaded}Installing…{:else if installing.total}{mb(installing.sent)} / {mb(installing.total)} MB{:else}Preparing…{/if}
        </span>
      </div>
      <div class="track"><div class="fill" class:pulse={uploaded} style:width="{uploaded ? 100 : pct}%"></div></div>
    </div>
  {/if}

  {#if notice}
    <button class="notice" onclick={() => (notice = "")} title="Dismiss">{notice}</button>
  {/if}

  {#if message}
    <button class="error" onclick={() => (message = "")} title="Dismiss">{message}</button>
  {/if}

  <div class="list">
    {#if !ready}
      <p class="hint">Connect a device to see its apps.</p>
    {:else if loading && !apps.length}
      <p class="hint">Loading…</p>
    {:else if !visible.length}
      <p class="hint">{apps.length ? "Nothing matches the filter." : "No apps found."}</p>
    {/if}
    {#each visible as pkg (pkg)}
      {@const fav = favoriteSet.has(pkg)}
      <div class="row">
        <button
          class="star"
          class:on={fav}
          title={fav ? "Remove from the remote" : "Add a button to the remote"}
          onclick={() => onToggleFavorite(pkg)}
        >{fav ? "★" : "☆"}</button>
        <span class="name" title={pkg}>{pkg}</span>
        <button class="plain" disabled={busy !== null} onclick={() => act("launch_app", pkg)}>Open</button>
        <button class="plain" disabled={busy !== null} title="Force stop" onclick={() => act("stop_app", pkg)}>Stop</button>
      </div>
    {/each}
  </div>
</section>

<style>
  .apps {
    display: flex;
    flex-direction: column;
    gap: 8px;
    flex: 1;
    min-height: 0;
  }
  .bar {
    display: flex;
    gap: 8px;
  }
  .bar.between {
    justify-content: space-between;
    align-items: center;
  }
  .apps.drop {
    outline: 2px dashed #5b8cff;
    outline-offset: 4px;
    border-radius: 12px;
  }
  .progress {
    display: flex;
    flex-direction: column;
    gap: 6px;
    background: #1b1d22;
    border-radius: 10px;
    padding: 8px 12px;
    font-size: 13px;
  }
  .progress .label {
    display: flex;
    gap: 8px;
    justify-content: space-between;
  }
  .progress .label > span:last-child {
    flex: none;
    opacity: 0.7;
  }
  .track {
    height: 4px;
    background: #2c2f37;
    border-radius: 2px;
    overflow: hidden;
  }
  .fill {
    height: 100%;
    background: #5b8cff;
    transition: width 0.15s;
  }
  .fill.pulse {
    animation: pulse 1.2s ease-in-out infinite;
  }
  @keyframes pulse {
    50% {
      opacity: 0.4;
    }
  }
  .notice {
    background: #1c3a26;
    border: 1px solid #2b6b3f;
    color: #b4ffc8;
    border-radius: 10px;
    padding: 8px 12px;
    text-align: left;
  }
  input:not([type]) {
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
  input:not([type]):focus {
    border-color: #5b8cff;
  }
  .check {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: 13px;
    opacity: 0.8;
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
    opacity: 0.4;
  }
  .plain {
    background: #23262d;
    border-radius: 9px;
    padding: 6px 10px;
    font-size: 13px;
    font-weight: 600;
    flex: none;
  }
  .plain:not(:disabled):hover {
    background: #2b2f38;
  }
  :global(.android) .list {
    max-height: 56vh;
  }
  :global(.android) .row button {
    min-width: 38px;
    min-height: 40px;
  }
  :global(.android) .row .name {
    white-space: normal;
    overflow-wrap: anywhere;
  }
  .list {
    flex: 1;
    min-height: 200px;
    overflow-y: auto;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .row {
    display: flex;
    align-items: center;
    gap: 6px;
    background: #1b1d22;
    border-radius: 10px;
    padding: 5px 6px;
  }
  .name {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: 13px;
  }
  .star {
    font-size: 16px;
    opacity: 0.5;
    padding: 0 4px;
    flex: none;
  }
  .star.on {
    opacity: 1;
    color: #ffd166;
  }
  .hint {
    margin: 8px 2px;
    opacity: 0.55;
    font-size: 13px;
  }
  .error {
    background: #3a1c1f;
    border: 1px solid #6b2b31;
    color: #ffb4b9;
    border-radius: 10px;
    padding: 8px 12px;
    text-align: left;
    white-space: pre-line;
  }
</style>
