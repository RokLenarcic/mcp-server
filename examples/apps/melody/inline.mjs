import { readFile, writeFile } from "node:fs/promises";

const output = new URL("../../../target/apps-example/", import.meta.url);
const template = await readFile(new URL("./melody.html", import.meta.url), "utf8");
const bundle = await readFile(new URL("js/melody.js", output), "utf8");
const marker = "<!-- MELODY_JS -->";

if (!template.includes(marker)) {
  throw new Error(`Missing ${marker} in the melody HTML template`);
}

// A script-end tag inside a JS string must not terminate the HTML script element.
const script = bundle.replace(/<\/script/gi, (tag) => "<\\/" + tag.slice(2));
await writeFile(new URL("melody.html", output), template.replace(marker, () => `<script>${script}</script>`));
console.log("Wrote target/apps-example/melody.html");
