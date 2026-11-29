// Web Speech API shim for the Android app.
//
// Android's WebView does not implement window.SpeechRecognition, so inside
// the Capacitor shell we provide a drop-in replacement backed by the native
// Android SpeechRecognizer (see android/.../SpeechPlugin.java). It mimics the
// subset of the browser API that App.jsx uses: continuous, interimResults,
// lang, maxAlternatives, start/stop/abort and the onstart/onresult/onerror/
// onend callbacks. In a normal browser this module does nothing.
//
// Recognizers deliver the whole utterance so far ("we are going to"). The app
// only looks at the last word of an interim result, so when several words
// arrive at once it skips some, falls behind and only catches up at the end
// of the sentence. We therefore emit one event per newly recognized word,
// carrying it with up to two preceding words and flagged final: for final
// results the app matches word pairs/triples across its look-ahead window,
// which lets it catch up immediately if it fell behind.
import { Capacitor } from "@capacitor/core";
import { NativeSpeech } from "./nativeSpeech";

// Only one native recognizer exists. Every start() opens a new numbered
// session and the native side tags each event with it, so late events from
// a session that was already stopped or replaced are ignored.
let activeInstance = null;
let nextSession = 1;
let listenersReady = null;

// Number of words of the current utterance already delivered to the app.
// Only grows within an utterance, so words the recognizer retracts and
// re-adds are not sent twice.
let deliveredCount = 0;

function deliverText(inst, text, isFinal) {
  const words = String(text).trim().split(/\s+/).filter(Boolean);
  if (!inst.interimResults) {
    if (isFinal && words.length) inst._emit("onresult", makeEvent(words.join(" "), true));
    return;
  }
  // Only words at positions not delivered yet. Recognizers often revise
  // earlier words ("you're" -> "your"); re-sending those would make the app
  // search for them again *ahead* of the reader and jump to a later
  // occurrence of the same phrase.
  for (let k = deliveredCount; k < words.length; k++) {
    const context = words.slice(Math.max(0, k - 2), k + 1).join(" ");
    inst._emit("onresult", makeEvent(context, true));
  }
  deliveredCount = Math.max(deliveredCount, words.length);
}

// One-time model setup (Vosk engine): show progress over the app.
let progressEl = null;
function showModelProgress(percent) {
  if (percent >= 100) {
    progressEl?.remove();
    progressEl = null;
    return;
  }
  if (!progressEl) {
    progressEl = document.createElement("div");
    progressEl.setAttribute("role", "status");
    progressEl.style.cssText =
      "position:fixed;left:50%;top:50%;transform:translate(-50%,-50%);z-index:99999;" +
      "background:rgba(20,20,20,.95);color:#fff;padding:18px 22px;border-radius:14px;" +
      "font:15px/1.4 system-ui,sans-serif;text-align:center;max-width:80vw;" +
      "box-shadow:0 8px 30px rgba(0,0,0,.6)";
    document.body.appendChild(progressEl);
  }
  progressEl.textContent = `Preparing offline speech model (one-time)\u2026 ${percent}%`;
}

const ownerOf = (session) =>
  activeInstance && activeInstance._session === session ? activeInstance : null;

function makeEvent(text, isFinal) {
  const alternative = { transcript: text, confidence: isFinal ? 1 : 0 };
  const result = { 0: alternative, length: 1, isFinal, item: () => alternative };
  const results = { 0: result, length: 1, item: () => result };
  return { results, resultIndex: 0 };
}

function ensureListeners() {
  if (listenersReady) return listenersReady;
  listenersReady = Promise.all([
    NativeSpeech.addListener("start", ({ session }) =>
      ownerOf(session)?._emit("onstart", {})
    ),
    NativeSpeech.addListener("result", ({ session, text, isFinal }) => {
      const inst = ownerOf(session);
      if (inst && text) deliverText(inst, text, !!isFinal);
      // A finished utterance always resets the word tracking, even if its
      // session was already replaced.
      if (isFinal) deliveredCount = 0;
    }),
    NativeSpeech.addListener("modelProgress", ({ percent }) =>
      showModelProgress(Number(percent) || 0)
    ),
    NativeSpeech.addListener("error", ({ session, error }) =>
      ownerOf(session)?._emit("onerror", { error })
    ),
    NativeSpeech.addListener("end", ({ session }) => {
      const inst = ownerOf(session);
      if (!inst) return;
      activeInstance = null;
      inst._emit("onend", {});
    }),
  ]);
  return listenersReady;
}

class NativeSpeechRecognition {
  constructor() {
    this.continuous = false;
    this.interimResults = false;
    this.lang = navigator.language || "en-US";
    this.maxAlternatives = 1;
    // Non-standard: script lines, used to focus recognition on the script.
    this.scriptLines = null;
    this.onstart = null;
    this.onresult = null;
    this.onerror = null;
    this.onend = null;
    this._session = 0;
  }

  _emit(name, event) {
    try {
      this[name] && this[name](event);
    } catch (e) {
      console.error(`SpeechRecognition ${name} handler failed`, e);
    }
  }

  start() {
    // Starting a new instance silently takes over from the previous one
    // (the app always discards the old instance before starting a new one).
    activeInstance = this;
    const session = (this._session = nextSession++);
    ensureListeners()
      .then(() =>
        NativeSpeech.start({
          session,
          lang: this.lang,
          continuous: !!this.continuous,
          interimResults: !!this.interimResults,
          scriptLines: Array.isArray(this.scriptLines) ? this.scriptLines : [],
        })
      )
      .catch((err) => {
        if (ownerOf(session) !== this) return;
        const msg = String(err?.message || err || "");
        this._emit("onerror", {
          error: /permission/i.test(msg) ? "not-allowed" : "service-not-allowed",
        });
        activeInstance = null;
        this._emit("onend", {});
      });
  }

  stop() {
    if (activeInstance !== this) return;
    NativeSpeech.stop({ session: this._session }).catch(() => {});
  }

  abort() {
    if (activeInstance !== this) return;
    activeInstance = null;
    NativeSpeech.stop({ session: this._session }).catch(() => {});
  }
}

if (Capacitor.isNativePlatform() && Capacitor.isPluginAvailable("NativeSpeech")) {
  window.SpeechRecognition = NativeSpeechRecognition;
  window.webkitSpeechRecognition = NativeSpeechRecognition;
}
