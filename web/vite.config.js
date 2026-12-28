import {defineConfig} from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  build: {
    // Keep the demo server's allowlist limited to the three public assets.
    rolldownOptions: {
      output: {entryFileNames: "app.js", assetFileNames: "app[extname]"},
    },
  },
});
