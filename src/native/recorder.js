// Audio takes in the Android app: records the microphone that voice tracking
// already uses (one external mic can't be opened by two apps at once).
// Saved as WAV in Music/Smart Teleprompter. Not available in browsers.
import { Capacitor } from "@capacitor/core";
import { NativeSpeech } from "./nativeSpeech";

export const recordingSupported =
  Capacitor.isNativePlatform() && Capacitor.isPluginAvailable("NativeSpeech");

export const startRecording = () => NativeSpeech.startRecording();

// Resolves to { savedTo } (a path such as "Music/Smart Teleprompter/Take_….wav").
export const stopRecording = () => NativeSpeech.stopRecording();

// The app went to the background, so the take was ended and saved natively.
export const onRecordingStopped = (callback) =>
  NativeSpeech.addListener("recordingStopped", callback);
