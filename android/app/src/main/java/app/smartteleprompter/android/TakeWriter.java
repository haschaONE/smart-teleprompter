package app.smartteleprompter.android;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Writes one audio take as 16-bit mono WAV, first to the app's cache, then
 * publishes it to Music/Smart Teleprompter where file managers, editing apps
 * and USB transfer can see it. Not thread-safe: the caller serializes access.
 */
final class TakeWriter {

    static final String FOLDER = "Smart Teleprompter";
    private static final int HEADER_BYTES = 44;

    private final Context context;
    private final int sampleRate;
    private final String name;
    private final File temp;
    private final OutputStream out;
    private final byte[] bytes = new byte[8192];
    private long dataBytes = 0;

    TakeWriter(Context context, int sampleRate) throws IOException {
        this.context = context.getApplicationContext();
        this.sampleRate = sampleRate;
        this.name = "Take_" + new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date()) + ".wav";
        this.temp = new File(context.getCacheDir(), name);
        this.out = new BufferedOutputStream(new FileOutputStream(temp), 64 * 1024);
        // Placeholder header; finish() patches the sizes. The sample rate is
        // written right away so a take left behind by a crash can be recovered.
        out.write(header());
    }

    // Wraps a take left in the cache by a crash (see recoverLeftovers).
    private TakeWriter(Context context, File leftover, int sampleRate) throws IOException {
        this.context = context.getApplicationContext();
        this.sampleRate = sampleRate;
        this.name = leftover.getName();
        this.temp = leftover;
        this.out = new java.io.ByteArrayOutputStream();
        this.dataBytes = Math.max(0, leftover.length() - HEADER_BYTES);
    }

    /**
     * Publishes takes that were still being recorded when the app was killed,
     * so no recording is ever lost. Call once at startup, off the main thread.
     */
    static void recoverLeftovers(Context context) {
        File[] files = context.getCacheDir().listFiles((dir, n) -> n.startsWith("Take_") && n.endsWith(".wav"));
        if (files == null) return;
        for (File f : files) {
            // A take written to in the last seconds may be the one being
            // recorded right now; it is picked up on a later start instead.
            if (System.currentTimeMillis() - f.lastModified() < 10_000) continue;
            try {
                if (f.length() <= HEADER_BYTES) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    continue;
                }
                int rate;
                try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                    raf.seek(24);
                    rate = Integer.reverseBytes(raf.readInt());
                }
                if (rate < 8000 || rate > 192000) rate = 48000;
                new TakeWriter(context, f, rate).finish();
            } catch (Exception e) {
                android.util.Log.w("TakeWriter", "Could not recover " + f, e);
            }
        }
    }

    void write(short[] samples, int count) throws IOException {
        int i = 0;
        while (i < count) {
            int n = Math.min(count - i, bytes.length / 2);
            for (int k = 0; k < n; k++) {
                short s = samples[i + k];
                bytes[2 * k] = (byte) (s & 0xff);
                bytes[2 * k + 1] = (byte) ((s >> 8) & 0xff);
            }
            out.write(bytes, 0, n * 2);
            dataBytes += n * 2L;
            i += n;
        }
    }

    double seconds() {
        return dataBytes / 2.0 / sampleRate;
    }

    /** Closes the file and publishes it; returns where it was saved. */
    String finish() throws IOException {
        out.close();
        try (RandomAccessFile raf = new RandomAccessFile(temp, "rw")) {
            raf.seek(0);
            raf.write(header());
        }
        try {
            return publish();
        } finally {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
    }

    /** Drops the take without saving it. */
    void discard() {
        try {
            out.close();
        } catch (IOException ignored) {}
        //noinspection ResultOfMethodCallIgnored
        temp.delete();
    }

    private String publish() throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav");
            values.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/" + FOLDER);
            values.put(MediaStore.Audio.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("Could not create the audio file");
            try (InputStream in = new FileInputStream(temp); OutputStream os = resolver.openOutputStream(uri)) {
                if (os == null) throw new IOException("Could not open the audio file");
                copy(in, os);
            } catch (IOException e) {
                resolver.delete(uri, null, null);
                throw e;
            }
            values.clear();
            values.put(MediaStore.Audio.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return Environment.DIRECTORY_MUSIC + "/" + FOLDER + "/" + name;
        }
        // Android 9 and older: app folder, no storage permission needed.
        File dir = new File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), FOLDER);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
        File target = new File(dir, name);
        try (InputStream in = new FileInputStream(temp); OutputStream os = new FileOutputStream(target)) {
            copy(in, os);
        }
        return target.getAbsolutePath();
    }

    private byte[] header() {
        long riffSize = 36 + dataBytes;
        int byteRate = sampleRate * 2;
        byte[] h = new byte[HEADER_BYTES];
        putAscii(h, 0, "RIFF");
        putInt(h, 4, (int) riffSize);
        putAscii(h, 8, "WAVE");
        putAscii(h, 12, "fmt ");
        putInt(h, 16, 16); // PCM chunk size
        putShort(h, 20, 1); // PCM
        putShort(h, 22, 1); // mono
        putInt(h, 24, sampleRate);
        putInt(h, 28, byteRate);
        putShort(h, 32, 2); // block align
        putShort(h, 34, 16); // bits per sample
        putAscii(h, 36, "data");
        putInt(h, 40, (int) dataBytes);
        return h;
    }

    private static void putAscii(byte[] b, int at, String s) {
        for (int i = 0; i < 4; i++) b[at + i] = (byte) s.charAt(i);
    }

    private static void putInt(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >> 8);
        b[at + 2] = (byte) (v >> 16);
        b[at + 3] = (byte) (v >> 24);
    }

    private static void putShort(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >> 8);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
}
