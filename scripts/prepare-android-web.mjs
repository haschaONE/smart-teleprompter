// Prepares the web build for the Android (Capacitor) shell.
//
// `vite build` emits the landing page as index.html and the teleprompter as
// app.html. Inside the Android app there is no reason to show the marketing
// landing page, so we copy dist/ to dist-android/ and make app.html the entry
// point (Capacitor always loads index.html). The service worker is dropped:
// the app files are already bundled inside the APK, so offline caching is
// redundant there and would only risk serving stale files after an update.
import { cpSync, existsSync, renameSync, rmSync } from "node:fs";
import { resolve } from "node:path";

const root = resolve(import.meta.dirname, "..");
const src = resolve(root, "dist");
const out = resolve(root, "dist-android");

if (!existsSync(resolve(src, "app.html"))) {
  console.error("dist/app.html not found - run `vite build` first.");
  process.exit(1);
}

rmSync(out, { recursive: true, force: true });
cpSync(src, out, { recursive: true });
rmSync(resolve(out, "index.html"));
renameSync(resolve(out, "app.html"), resolve(out, "index.html"));
for (const f of ["sw.js", "_headers", "_redirects", "sitemap.xml", "robots.txt"]) {
  rmSync(resolve(out, f), { force: true });
}
rmSync(resolve(out, ".well-known"), { recursive: true, force: true });

console.log("dist-android/ ready (entry: app.html -> index.html)");
