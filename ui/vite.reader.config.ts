import { defineConfig } from "vite";
import { resolve } from "node:path";

/**
 * 阅读页渲染器构建配置。
 *
 * 与 Halo 控制台 UI 的构建完全独立：这里不做依赖外部化，
 * 而是把 markdown-it / katex / prism / mermaid 按需打进静态产物，
 * 输出到 ui/build/reader-dist，由根项目的 Gradle 任务拷贝到插件 JAR 的 static/reader。
 */
export default defineConfig({
  root: __dirname,
  base: "./",
  worker: {
    format: "es",
  },
  build: {
    outDir: resolve(__dirname, "build/reader-dist"),
    emptyOutDir: true,
    target: "es2020",
    assetsDir: "assets",
    rollupOptions: {
      input: resolve(__dirname, "src/reader/index.ts"),
      output: {
        entryFileNames: "reader.js",
        chunkFileNames: "chunks/[name]-[hash].js",
        assetFileNames: "assets/[name]-[hash][extname]",
        format: "es",
      },
    },
  },
});
