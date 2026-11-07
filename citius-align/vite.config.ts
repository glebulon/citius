import { defineConfig } from "vite";
export default defineConfig({
  root: "web",
  base: "./",
  server: { host: "127.0.0.1", port: 5173, strictPort: true },
  preview: { host: "127.0.0.1", port: 4173, strictPort: true },
  build: { outDir: "../output/web", emptyOutDir: true },
  worker: { format: "es" },
});
