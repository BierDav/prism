import tool from "./tool.ts";

if (typeof tool !== "function") {
  throw new TypeError("The saved tool must export a default function.");
}

const args = await Bun.file("args.json").json();
const result = await tool(args);
const json = JSON.stringify(result === undefined ? null : result);
if (json === undefined) {
  throw new TypeError("The saved tool must return a JSON result.");
}
await Bun.write("result.json", json);
