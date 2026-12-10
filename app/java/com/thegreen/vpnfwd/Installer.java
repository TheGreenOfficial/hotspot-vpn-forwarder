package com.thegreen.vpnfwd;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.app.PendingIntent;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;

/** Installs the APKs that ship inside our own APK (assets/) through Android's normal installer. */
public class Installer extends BroadcastReceiver {
    static final String PKG_SHIZUKU = "moe.shizuku.privileged.api";
    static final String PKG_SHIZZI = "dev.shizzi";

    /** true only for the Xiaomi-fixed fork (thedjchi); the official 13.6.0 crashes on Xiaomi user services */
    static boolean shizukuIsFixedFork(Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(PKG_SHIZUKU, 0).versionName;
            return v != null && v.contains("thedjchi");
        } catch (Throwable t) { return false; }
    }

    static boolean installed(Context c, String pkg) {
        try { c.getPackageManager().getPackageInfo(pkg, 0); return true; } catch (Throwable t) { return false; }
    }

    /** @return true if the install dialog was started; false if the user first has to allow installs from this app */
    static boolean install(Activity a, String asset) {
        PackageManager pm = a.getPackageManager();
        if (!pm.canRequestPackageInstalls()) {
            Toast.makeText(a, "Allow \"Install unknown apps\" for VPN Forwarder, then come back and tap again", Toast.LENGTH_LONG).show();
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
            return false;
        }
        try {
            PackageInstaller pi = pm.getPackageInstaller();
            PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            int id = pi.createSession(sp);
            PackageInstaller.Session s = pi.openSession(id);
            InputStream in = a.getAssets().open(asset);
            OutputStream out = s.openWrite("app.apk", 0, -1);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            s.fsync(out);
            out.close();
            in.close();
            Intent cb = new Intent(a, Installer.class).setPackage(a.getPackageName()).putExtra("asset", asset);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent p = PendingIntent.getBroadcast(a, id, cb, flags);
            s.commit(p.getIntentSender());
            s.close();
            return true;
        } catch (Throwable t) {
            AppLog.i("install " + asset + " failed: " + t);
            Toast.makeText(a, "Install failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onReceive(Context c, Intent i) {
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = (Intent) i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) { confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(confirm); }
        } else if (st == PackageInstaller.STATUS_SUCCESS) {
            AppLog.i("Installed " + i.getStringExtra("asset"));
        } else {
            String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            AppLog.i("Install status " + st + ": " + msg);
            Toast.makeText(c, "Install didn't finish: " + msg, Toast.LENGTH_LONG).show();
        }
    }
}
