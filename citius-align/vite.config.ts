import { defineConfig } from "vite";
// The Garmin Personal API refuses browser CORS preflights, so heart-rate
// requests go through this same-origin proxy on the local dev/preview server.
// It forwards to Garmin verbatim (including the Authorization header) and
// logs nothing; keys and tokens never touch disk. Static hosting has no
// proxy, so the feature is local-only unless the host provides one.
const garmin = {
  "/garmin-api": {
    target: "https://personal.connectapi.garmin.com",
    changeOrigin: true,
    rewrite: (path: string) => path.replace(/^\/garmin-api/, ""),
  },
};
export default defineConfig({
  root: "web",
  base: "./",
  server: { host: "127.0.0.1", port: 5173, strictPort: true, proxy: garmin },
  preview: { host: "127.0.0.1", port: 4173, strictPort: true, proxy: garmin },
  build: { outDir: "../output/web", emptyOutDir: true },
  worker: { format: "es" },
});
