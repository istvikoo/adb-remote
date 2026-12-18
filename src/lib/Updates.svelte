<script lang="ts">
  import { invoke } from "@tauri-apps/api/core";
  import { getVersion } from "@tauri-apps/api/app";
  import { onMount } from "svelte";

  let { expanded }: { expanded: boolean } = $props();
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
      const response = await fetch("https://api.github.com/repos/istvikoo/adb-remote/releases/latest", {
        signal: controller.signal,
        cache: "no-cache",
      });
      if (!response.ok) throw new Error(String(response.status));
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
      await invoke("open_release");
      status = "";
    } catch {
      status = "Could not open browser";
    }
  }

  onMount(() => { check(false); });
</script>

{#if expanded || available}
  <div aria-live="polite">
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
