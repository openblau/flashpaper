import { defineConfig, exports } from "cf/config"

export default defineConfig({ worker: {
  name: "flashpaper-live",
  compatibilityDate: "2026-12-13",
  compatibilityFlags: ["enable_ctx_exports"],
  entrypoint: "./worker.js",
  workersDev: true,
  exports: { Live: exports.durableObject({ storage: "sqlite" }) }
} })
