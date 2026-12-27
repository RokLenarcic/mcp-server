import { readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const output = process.env.MELODY_OUTPUT_DIR ?? fileURLToPath(new URL("../../../target/apps-example/", import.meta.url));
const template = await readFile(new URL("./melody.html", import.meta.url), "utf8");
const bundle = await readFile(join(output, "melody.js"), "utf8");
const marker = "<!-- MELODY_JS -->";

if (!template.includes(marker)) {
  throw new Error(`Missing ${marker} in the melody HTML template`);
}

// A script-end tag inside a JS string must not terminate the HTML script element.
const script = bundle.replace(/<\/script/gi, (tag) => "<\\/" + tag.slice(2));
const html = join(output, "melody.html");
await writeFile(html, template.replace(marker, () => `<script>${script}</script>`));
console.log(`Wrote ${html}`);
