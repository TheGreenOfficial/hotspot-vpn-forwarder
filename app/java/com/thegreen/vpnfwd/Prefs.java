package com.thegreen.vpnfwd;

import android.content.Context;
import android.content.SharedPreferences;

/** All settings in one place. Safe to call from the service and the activity. */
final class Prefs {
    static final int POLICY_AUTO = 0;      // use VPN when present, else direct
    static final int POLICY_VPN_ONLY = 1;  // kill switch: never go direct
    static final int POLICY_DIRECT = 2;    // ignore the VPN (plain hotspot proxy)

    private static SharedPreferences sp;

    private Prefs() {}

    static synchronized void init(Context c) {
        if (sp == null) sp = c.getApplicationContext().getSharedPreferences("cfg", Context.MODE_PRIVATE);
    }

    static int port()            { return sp.getInt("port", 8282); }
    static int policy()          { return sp.getInt("policy", POLICY_AUTO); }
    static int graceSec()        { return sp.getInt("grace", 6); }
    static boolean udp()         { return sp.getBoolean("udp", true); }
    static boolean strictBind()  { return sp.getBoolean("strict", false); }
    static boolean root()        { return sp.getBoolean("root", false); }
    static boolean dnsRedirect() { return sp.getBoolean("dnsredir", true); }
    static boolean blockV6()     { return sp.getBoolean("blockv6", true); }
    static boolean privateOnly() { return sp.getBoolean("privonly", true); }

    static boolean getWant() { return sp.getBoolean("want_sharing", false); }

    static String str(String k) { return sp.getString(k, ""); }
    static void setStr(String k, String v) { sp.edit().putString(k, v).apply(); }

    static void setInt(String k, int v)       { sp.edit().putInt(k, v).apply(); }
    static void setBool(String k, boolean v)  { sp.edit().putBoolean(k, v).apply(); }
}
