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
    const response = JSON.parse(data);
    pending.get(response.id)?.(response);
    pending.delete(response.id);
  };
}

export function androidInvoke<T>(command: string, args = {}): Promise<T> {
  return new Promise((resolve, reject) => {
    if (!bridge) return reject("Android bridge unavailable");
    bridge.postMessage(JSON.stringify({ id: ++id, command, ...args }));
    pending.set(id, ({ value, error }) => error ? reject(error) : resolve(value as T));
  });
}
