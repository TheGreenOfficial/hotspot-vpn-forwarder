package com.thegreen.vpnfwd;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** Small in-memory ring buffer so the UI can show what the service is doing. */
final class AppLog {
    private static final int MAX = 300;
    private static final ArrayList<String> LINES = new ArrayList<String>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private AppLog() {}

    static synchronized void i(String msg) {
        LINES.add(FMT.format(new Date()) + "  " + msg);
        if (LINES.size() > MAX) LINES.remove(0);
        Log.i("VpnFwd", msg);
    }

    static synchronized String dump(int last) {
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, LINES.size() - last);
        for (int k = from; k < LINES.size(); k++) sb.append(LINES.get(k)).append('\n');
        return sb.toString();
    }
}
