import { createRoot } from "react-dom/client";
import { Capacitor } from "@capacitor/core";
// Must run before App mounts: provides SpeechRecognition in the Android app.
import "./native/speechRecognitionShim";
import SmartTeleprompter from "./App";
import "./styles/index.css";

const root = createRoot(document.getElementById("root"));
root.render(<SmartTeleprompter />);

// Register the service worker (offline support / installable PWA).
// PROD-only so `vite dev` is never served stale files from the cache.
// Skipped in the Android app, which already ships all files inside the APK.
if (
  import.meta.env.PROD &&
  !Capacitor.isNativePlatform() &&
  "serviceWorker" in navigator
) {
  window.addEventListener("load", () => {
    navigator.serviceWorker.register("/sw.js").catch(() => {});
  });
}
