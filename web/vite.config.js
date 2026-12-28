import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";

export default defineConfig(({ mode }) => ({
  base: "./",
  plugins: [vue()],
  define: mode === "console" ? { "process.env.NODE_ENV": '"production"' } : {},
  build: mode === "console" ? {
    emptyOutDir: false,
    copyPublicDir: false,
    lib: { entry: mode + ".js", formats: ["es"], fileName: mode },
  } : {
    rolldownOptions: {
      output: { entryFileNames: "app.js", assetFileNames: "app[extname]" },
    },
  },
  test: { environment: "jsdom" },
}));
