package com.ktaolab.airwire;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Append-only trace of the whole Bluetooth conversation, one file per app launch, in
 * Android/data/com.ktaolab.airwire/files/. Every line: wall clock, ms since launch, text.
 */
final class TraceLog {
    private final File file;
    private Writer out;
    private final long t0 = System.nanoTime();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    TraceLog(Context ctx) {
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null) dir = ctx.getFilesDir();
        String name = "airwire-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".log";
        file = new File(dir, name);
        try {
            out = new java.io.OutputStreamWriter(new java.io.FileOutputStream(file, true), StandardCharsets.UTF_8);
        } catch (IOException e) {
            out = null;
        }
    }

    File file() {
        return file;
    }

    /** Formats and writes one line; returns the formatted line. */
    synchronized String line(String text) {
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        String l = clock.format(new Date()) + String.format(Locale.US, " %8d ", ms) + text;
        if (out != null) {
            try {
                out.write(l);
                out.write('\n');
                out.flush();
            } catch (IOException ignored) {
                // keep going without the file
            }
        }
        return l;
    }

    /** Last {@code maxBytes} of the file, for sharing. */
    synchronized String tail(int maxBytes) {
        try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
            long len = f.length();
            long from = Math.max(0, len - maxBytes);
            byte[] buf = new byte[(int) (len - from)];
            f.seek(from);
            f.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8);
            return from > 0 ? "[… first " + from + " bytes trimmed …]\n" + s : s;
        } catch (IOException e) {
            return "Could not read " + file + ": " + e;
        }
    }

    synchronized void close() {
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
            }
            out = null;
        }
    }
}
