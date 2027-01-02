// The one place that knows the two engines name the extension API differently. Both return promises in MV3.
export const api = globalThis.browser ?? globalThis.chrome;
