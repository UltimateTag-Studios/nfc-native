import resolve from "@rollup/plugin-node-resolve";

export default {
  input: "dist/esm/index.js",
  output: [
    {
      file: "dist/plugin.cjs.js",
      format: "cjs",
      sourcemap: true,
      inlineDynamicImports: true,
    },
    {
      file: "dist/esm/index.js",
      format: "es",
      sourcemap: true,
      inlineDynamicImports: true,
    },
  ],
  plugins: [resolve()],
  external: ["@capacitor/core"],
};
