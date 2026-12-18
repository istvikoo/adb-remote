import { invoke as desktopInvoke } from "@tauri-apps/api/core";

type Bridge = {
  postMessage(message: string): void;
  onmessage: (event: MessageEvent<string>) => void;
};

const bridge = typeof window !== "undefined" && (window as Window & { AndroidRemote?: Bridge }).AndroidRemote;
export const android = !!bridge;
let id = 0;
const pending = new Map<number, (response: { value: unknown; error?: string; progress?: [number, number] }) => void>();

if (bridge) {
  bridge.onmessage = ({ data }) => {
    if (!data.startsWith("{")) {
      const split = data.indexOf(":");
      const run = Number(data.slice(0, split));
      const bytes = Uint8Array.from(atob(data.slice(split + 1)), (c) => c.charCodeAt(0));
      window.dispatchEvent(new CustomEvent("android-video", { detail: { run, bytes } }));
      return;
    }
    const response = JSON.parse(data);
    pending.get(response.id)?.(response);
    if (!response.progress) pending.delete(response.id);
  };
}

function androidInvoke<T>(action: string, args: Record<string, unknown> = {}): Promise<T> {
  return new Promise((resolve, reject) => {
    if (!bridge) return reject("Android bridge unavailable");
    bridge.postMessage(JSON.stringify({ ...args, id: ++id, action }));
    pending.set(id, ({ value, error, progress }) => {
      if (progress && typeof args.onProgress === "function") args.onProgress(progress);
      else if (error) reject(error);
      else resolve(value as T);
    });
  });
}

export const invoke = android ? androidInvoke : desktopInvoke;
