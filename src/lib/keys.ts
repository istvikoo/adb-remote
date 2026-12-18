export const KEY = {
  up: 19, down: 20, left: 21, right: 22, ok: 23,
  back: 4, home: 3, menu: 82, power: 26,
  volUp: 24, volDown: 25, mute: 164,
  playPause: 85, rewind: 89, forward: 90, prev: 88, next: 87,
  del: 67, enter: 66, settings: 176,
} as const;

/** PC keys -> Android keycodes. true = repeat while held. */
const KEYBOARD: Record<string, [number, boolean]> = {
  ArrowUp: [KEY.up, true],
  ArrowDown: [KEY.down, true],
  ArrowLeft: [KEY.left, true],
  ArrowRight: [KEY.right, true],
  Enter: [KEY.ok, false],
  Escape: [KEY.back, false],
  Backspace: [KEY.del, true],
  Home: [KEY.home, false],
  " ": [KEY.playPause, false],
  "+": [KEY.volUp, true],
  "=": [KEY.volUp, true],
  "-": [KEY.volDown, true],
};
/** Letter shortcuts are matched by physical key so they work in any layout. */
const KEYBOARD_BY_CODE: Record<string, [number, boolean]> = {
  KeyM: [KEY.mute, false],
};
export const keyFor = (e: KeyboardEvent) => KEYBOARD[e.key] ?? KEYBOARD_BY_CODE[e.code];
