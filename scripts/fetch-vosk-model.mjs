// Downloads the offline English speech model (Vosk, ~40 MB) into the Android
// app's assets. It is bundled into the APK so recognition works offline and
// keeps the microphone open continuously. Skipped when already present.
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";

const MODEL = "vosk-model-small-en-us-0.15";
const URL = `https://alphacephei.com/vosk/models/${MODEL}.zip`;
const assets = resolve(import.meta.dirname, "../android/app/src/main/assets");
const target = resolve(assets, "vosk-model-en");

if (existsSync(resolve(target, "version.txt"))) {
  console.log("Vosk model already present");
  process.exit(0);
}

mkdirSync(assets, { recursive: true });
const zip = resolve(assets, `${MODEL}.zip`);
console.log(`Downloading ${URL} ...`);
const res = await fetch(URL);
if (!res.ok) throw new Error(`Download failed: ${res.status}`);
writeFileSync(zip, Buffer.from(await res.arrayBuffer()));
rmSync(target, { recursive: true, force: true });
execFileSync("unzip", ["-q", zip, "-d", assets]);
renameSync(resolve(assets, MODEL), target);
rmSync(zip);
// The app copies the model out of the APK once per version (see VoskEngine).
writeFileSync(resolve(target, "version.txt"), MODEL);
console.log(`Model ready in ${target}`);
