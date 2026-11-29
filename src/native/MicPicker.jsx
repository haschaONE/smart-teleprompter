// Microphone picker for the Android app: lists every connected input (phone
// mic, USB receivers such as the DJI Mic 2, wired and Bluetooth mics), lets
// the user pick one, and shows which mic Android is really recording from
// plus a live level meter. Renders nothing in browsers.
import { useEffect, useRef, useState } from "react";
import { Capacitor } from "@capacitor/core";
import { NativeSpeech } from "./nativeSpeech";

export const micPickerSupported =
  Capacitor.isNativePlatform() && Capacitor.isPluginAvailable("NativeSpeech");

const KIND_TAG = { usb: "USB", wired: "Wired", bluetooth: "Bluetooth", builtin: "Phone" };

function levelColor(db) {
  if (db > -6) return "#e53935";
  if (db > -20) return "#fdd835";
  return "#43a047";
}

export default function MicPicker({ uiOpacity = 0.9, openOnStart = true }) {
  const [open, setOpen] = useState(false);
  const [state, setState] = useState({
    devices: [],
    selected: "auto",
    selectedAvailable: true,
    active: null,
  });
  const [level, setLevel] = useState(-90);
  const levelTimer = useRef(null);

  useEffect(() => {
    if (!micPickerSupported) return;
    NativeSpeech.listMicrophones()
      .then((s) => setState(s))
      .catch(() => {});
    if (openOnStart) setOpen(true);
    const handles = [
      NativeSpeech.addListener("micDevicesChanged", (s) => setState(s)),
      NativeSpeech.addListener("micRouted", ({ active } = {}) =>
        setState((cur) => ({ ...cur, active: active || null }))
      ),
      NativeSpeech.addListener("micLevel", ({ db }) => {
        setLevel(Number(db));
        // Meter falls back to silence when the mic closes.
        clearTimeout(levelTimer.current);
        levelTimer.current = setTimeout(() => setLevel(-90), 600);
      }),
    ];
    return () => {
      handles.forEach((h) => Promise.resolve(h).then((x) => x?.remove?.()));
      clearTimeout(levelTimer.current);
    };
  }, [openOnStart]);

  // While the picker is open the mic runs, so the level meter shows input.
  useEffect(() => {
    if (!micPickerSupported) return;
    NativeSpeech.setMicTest({ on: open }).catch(() => {});
  }, [open]);

  if (!micPickerSupported) return null;

  const select = (key) =>
    NativeSpeech.selectMicrophone({ key })
      .then((s) => setState(s))
      .catch(() => {});

  const { devices, selected, selectedAvailable, active } = state;
  const external = devices.filter((d) => d.kind !== "builtin");
  const selectedDevice = devices.find((d) => d.key === selected);
  const autoTarget = external[0] || devices.find((d) => d.kind === "builtin");
  const chipLabel =
    active?.label ||
    (selected === "auto"
      ? autoTarget?.label || "Auto"
      : selectedDevice?.label || "Not connected");
  const activeMatches =
    active &&
    (selected === "auto" ? active.key === autoTarget?.key : active.key === selected);

  const meterPct = Math.max(0, Math.min(100, ((level + 60) / 60) * 100));

  const row = (key, title, subtitle) => {
    const checked = selected === key;
    return (
      <button
        key={key}
        type="button"
        role="radio"
        aria-checked={checked}
        onClick={() => select(key)}
        style={{
          display: "flex",
          alignItems: "center",
          gap: 12,
          width: "100%",
          textAlign: "left",
          padding: "12px 14px",
          marginBottom: 8,
          borderRadius: 12,
          border: checked ? "2px solid #43a047" : "1px solid rgba(255,255,255,0.15)",
          background: checked ? "rgba(67,160,71,0.15)" : "rgba(255,255,255,0.04)",
          color: "#fff",
          font: "15px/1.3 system-ui, sans-serif",
          cursor: "pointer",
        }}
      >
        <span
          aria-hidden="true"
          style={{
            flex: "0 0 auto",
            width: 18,
            height: 18,
            borderRadius: "50%",
            border: "2px solid " + (checked ? "#43a047" : "rgba(255,255,255,0.5)"),
            background: checked ? "radial-gradient(#43a047 45%, transparent 50%)" : "none",
          }}
        />
        <span style={{ minWidth: 0 }}>
          <span style={{ display: "block", fontWeight: 600 }}>{title}</span>
          {subtitle && (
            <span style={{ display: "block", opacity: 0.65, fontSize: 13 }}>{subtitle}</span>
          )}
        </span>
      </button>
    );
  };

  return (
    <>
      <button
        type="button"
        onClick={() => setOpen(true)}
        aria-label={`Microphone: ${chipLabel}. Change microphone`}
        style={{
          display: "flex",
          alignItems: "center",
          gap: 6,
          height: 44,
          maxWidth: 190,
          padding: "0 12px",
          flex: "0 0 auto",
          borderRadius: 8,
          border: "none",
          background: "#0f0f0f",
          color: "#fff",
          opacity: uiOpacity,
          font: "600 13px/1 system-ui, sans-serif",
          cursor: "pointer",
        }}
      >
        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
          <rect x="9" y="3" width="6" height="11" rx="3" />
          <path d="M5 11a7 7 0 0 0 14 0M12 18v3" />
        </svg>
        <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
          {chipLabel}
        </span>
        <span aria-hidden="true">▾</span>
      </button>

      {open && (
        <div
          role="dialog"
          aria-modal="true"
          aria-label="Choose microphone"
          onClick={(e) => e.target === e.currentTarget && setOpen(false)}
          style={{
            position: "fixed",
            inset: 0,
            zIndex: 20000,
            background: "rgba(0,0,0,0.7)",
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            padding: 16,
          }}
        >
          <div
            style={{
              width: "100%",
              maxWidth: 440,
              maxHeight: "90vh",
              overflowY: "auto",
              background: "#161616",
              color: "#fff",
              borderRadius: 16,
              padding: 20,
              boxShadow: "0 10px 40px rgba(0,0,0,0.6)",
              font: "15px/1.4 system-ui, sans-serif",
            }}
          >
            <h2 style={{ margin: "0 0 4px", fontSize: 20 }}>Microphone</h2>
            <p style={{ margin: "0 0 16px", opacity: 0.7, fontSize: 14 }}>
              Used for voice tracking and audio recording.
            </p>

            <div role="radiogroup" aria-label="Microphones">
              {row(
                "auto",
                "Automatic",
                autoTarget ? `Uses: ${autoTarget.label}` : "Prefers a plugged-in mic"
              )}
              {devices.map((d) => row(d.key, d.label, KIND_TAG[d.kind] || ""))}
              {selected !== "auto" && !selectedAvailable &&
                row(selected, "Selected mic (not connected)", "Will be used again when plugged in")}
            </div>

            {external.length === 0 && (
              <p
                style={{
                  margin: "4px 0 12px",
                  padding: "10px 12px",
                  borderRadius: 10,
                  background: "rgba(253,216,53,0.12)",
                  color: "#fdd835",
                  fontSize: 14,
                }}
              >
                No external microphone found. Plug in your DJI receiver (USB-C); it
                appears here automatically.
              </p>
            )}

            <div style={{ marginTop: 8, fontSize: 14 }}>
              <div style={{ marginBottom: 6 }}>
                Recording from:{" "}
                <strong style={{ color: activeMatches ? "#66bb6a" : "#fdd835" }}>
                  {active ? active.label : "…"}
                </strong>
                {active && (activeMatches ? " ✓" : " (not the selected mic)")}
              </div>
              <div
                aria-label="Input level"
                style={{
                  height: 12,
                  borderRadius: 6,
                  background: "rgba(255,255,255,0.1)",
                  overflow: "hidden",
                }}
              >
                <div
                  style={{
                    width: `${meterPct}%`,
                    height: "100%",
                    background: levelColor(level),
                    transition: "width 90ms linear",
                  }}
                />
              </div>
              <div style={{ marginTop: 6, opacity: 0.65, fontSize: 13 }}>
                Speak to test: the bar should move with your voice.
              </div>
            </div>

            <button
              type="button"
              onClick={() => setOpen(false)}
              style={{
                marginTop: 18,
                width: "100%",
                padding: "12px 0",
                borderRadius: 12,
                border: "none",
                background: "#43a047",
                color: "#fff",
                font: "600 16px/1 system-ui, sans-serif",
                cursor: "pointer",
              }}
            >
              Done
            </button>
          </div>
        </div>
      )}
    </>
  );
}
