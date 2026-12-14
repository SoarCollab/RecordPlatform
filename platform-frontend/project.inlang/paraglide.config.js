import { defineConfig } from "@inlang/paraglide-js";

export default defineConfig({
  outdir: "./src/lib/paraglide",
  strategy: ["localStorage", "globalVariable", "baseLocale"],
  outputStructure: "locale-modules",
  emitTsDeclarations: true,
  disableAsyncLocalStorage: true,
});
