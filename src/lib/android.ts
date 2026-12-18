import { invoke as desktopInvoke } from "@tauri-apps/api/core";

type Bridge = {
  postMessage(message: string): void;
  onmessage: (event: MessageEvent<string>) => void;
};

const bridge = typeof window !== "undefined" && (window as Window & { AndroidRemote?: Bridge }).AndroidRemote;
export const android = !!bridge;
let id = 0;
const pending = new Map<number, (response: { value: unknown; error?: string }) => void>();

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
    pending.delete(response.id);
  };
}

function androidInvoke<T>(command: string, args = {}): Promise<T> {
  return new Promise((resolve, reject) => {
    if (!bridge) return reject("Android bridge unavailable");
    bridge.postMessage(JSON.stringify({ id: ++id, command, ...args }));
    pending.set(id, ({ value, error }) => error ? reject(error) : resolve(value as T));
  });
}

export const invoke = android ? androidInvoke : desktopInvoke;
