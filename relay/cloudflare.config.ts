import { bindings, defineConfig, exports } from "cf/config"

export default defineConfig({ worker: {
  name: "flashpaper-live",
  compatibilityDate: "2026-12-13",
  compatibilityFlags: ["enable_ctx_exports"],
  entrypoint: "./worker.js",
  workersDev: true,
  // Firebase project whose peerPush function mints and redeems stream tickets.
  env: { PEER_PUSH_PROJECT: bindings.text(process.env.FLASHPAPER_PROJECT_ID || "flashpaper-app") },
  exports: { Live: exports.durableObject({ storage: "sqlite" }) }
} })
