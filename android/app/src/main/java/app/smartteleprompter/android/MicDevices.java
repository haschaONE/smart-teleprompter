package app.smartteleprompter.android;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import java.util.ArrayList;
import java.util.List;

/**
 * The microphones the user can pick from. A device is identified by a stable
 * key (type + name + address) because Android hands out a new id every time
 * a device is plugged in again.
 */
final class MicDevices {

    private MicDevices() {}

    static List<AudioDeviceInfo> list(Context context) {
        List<AudioDeviceInfo> out = new ArrayList<>();
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return out;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (rank(d) >= 0) out.add(d);
        }
        return out;
    }

    static String key(AudioDeviceInfo d) {
        String address = Build.VERSION.SDK_INT >= 28 ? d.getAddress() : "";
        return d.getType() + ":" + d.getProductName() + ":" + address;
    }

    static AudioDeviceInfo find(Context context, String key) {
        if (key == null) return null;
        for (AudioDeviceInfo d : list(context)) {
            if (key.equals(key(d))) return d;
        }
        return null;
    }

    /** Automatic choice: USB > wired > Bluetooth > built-in (null = system default). */
    static AudioDeviceInfo bestExternal(Context context) {
        AudioDeviceInfo best = null;
        int bestRank = 0;
        for (AudioDeviceInfo d : list(context)) {
            int r = rank(d);
            if (r > bestRank) {
                best = d;
                bestRank = r;
            }
        }
        return best;
    }

    static boolean isBluetoothSco(AudioDeviceInfo d) {
        return d != null && d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO;
    }

    /** -1: not a microphone the user should pick; 0: built-in; higher: preferred. */
    private static int rank(AudioDeviceInfo d) {
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return 4;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
                return 3;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                return 1;
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                return 0;
            default:
                if (Build.VERSION.SDK_INT >= 31 && d.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET) return 2;
                return -1;
        }
    }

    static String kind(AudioDeviceInfo d) {
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return "usb";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
                return "wired";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                return "bluetooth";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                return "builtin";
            default:
                return "bluetooth"; // BLE headset
        }
    }

    static String label(AudioDeviceInfo d) {
        String name = d.getProductName() == null ? "" : d.getProductName().toString().trim();
        switch (kind(d)) {
            case "builtin": {
                String where = Build.VERSION.SDK_INT >= 28 ? d.getAddress() : "";
                return "Phone microphone" + (where != null && !where.isEmpty() ? " (" + where + ")" : "");
            }
            case "usb":
                return name.isEmpty() ? "USB microphone" : name;
            case "wired":
                return name.isEmpty() ? "Wired microphone" : name + " (wired)";
            default:
                return (name.isEmpty() ? "Bluetooth microphone" : name) + " (Bluetooth)";
        }
    }

    static JSObject describe(AudioDeviceInfo d) {
        JSObject o = new JSObject();
        o.put("key", key(d));
        o.put("label", label(d));
        o.put("kind", kind(d));
        return o;
    }

    static JSArray describeAll(Context context) {
        JSArray arr = new JSArray();
        List<AudioDeviceInfo> devices = list(context);
        // External microphones first, so the one the user plugged in is on top.
        devices.sort((a, b) -> Integer.compare(rank(b), rank(a)));
        for (AudioDeviceInfo d : devices) arr.put(describe(d));
        return arr;
    }
}
