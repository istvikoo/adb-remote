<script lang="ts">
  import { android, invoke } from "$lib/android";
  import { getVersion } from "@tauri-apps/api/app";
  import { onMount } from "svelte";

  let { expanded, onDebug }: { expanded: boolean; onDebug: () => void } = $props();
  let checking = $state(false);
  let available = $state("");
  let status = $state("");

  async function check(manual: boolean) {
    if (checking) return;
    checking = true;
    status = "";
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 8000);
    try {
      const releases = "https://api.github.com/repos/istvikoo/adb-remote/releases";
      const response = await fetch(android ? releases : releases + "/latest", {
        signal: controller.signal,
        cache: "no-cache",
      });
      if (!response.ok) throw new Error(String(response.status));
      if (android) {
        const version = await invoke<string>("android_version");
        const current = version.split(".").map(Number);
        available = "";
        type Release = { draft: boolean; prerelease: boolean; tag_name: string; assets: { name: string }[] };
        const list: Release[] = await response.json();
        for (const release of list) {
          if (release.draft || release.prerelease || !release.assets.some((a) => /\.apk$/i.test(a.name))) continue;
          const tag = release.tag_name;
          if (!/^(?:android-)?v?\d+\.\d+(?:\.\d+)?$/.test(tag)) continue;
          const parts = tag.replace(/^(?:android-)?v?/, "").split(".").map(Number);
          const delta = parts.map((n, i) => n - (current[i] ?? 0));
          if ((delta.find((n) => n !== 0) ?? 0) > 0) {
            available = tag;
            break;
          }
        }
        if (manual && !available) status = "No newer APK · v" + version;
        return;
      }
      const { tag_name: tag } = await response.json();
      available = (await invoke<boolean>("has_update", { tag })) ? tag : "";
      if (manual && !available) status = `Up to date · v${await getVersion()}`;
    } catch {
      if (manual) status = "Could not check GitHub";
    } finally {
      clearTimeout(timeout);
      checking = false;
    }
  }

  async function openRelease() {
    try {
      await invoke("open_release", android ? { tag: available } : {});
      status = "";
    } catch {
      status = "Could not open browser";
    }
  }

  onMount(() => { check(false); });
</script>

{#if expanded || available}
  <div aria-live="polite">
    {#if expanded}
      <button onclick={onDebug}>Debug</button>
    {/if}
    {#if available}
      <span>{status || `Update available · ${available}`}</span>
      <button onclick={openRelease}>Open release ↗</button>
    {:else}
      <span>{status}</span>
      <button disabled={checking} onclick={() => check(true)}>
        {checking ? "Checking…" : "Check for updates"}
      </button>
    {/if}
  </div>
{/if}

<style>
  div {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-size: 12px;
    gap: 6px;
  }
  span { flex: 1; overflow-wrap: anywhere; }
  button {
    background: none;
    border: 0;
    color: #91b5ff;
    font: inherit;
    padding: 5px 0;
    cursor: pointer;
  }
  button:disabled { opacity: 0.6; }
</style>
