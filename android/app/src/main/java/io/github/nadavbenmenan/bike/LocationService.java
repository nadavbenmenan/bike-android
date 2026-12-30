package io.github.nadavbenmenan.bike;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import androidx.core.app.NotificationCompat;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationCallback;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationResult;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.Priority;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * רכיבה ברקע: שירות בחזית עם התראה קבועה, שממשיך כשהמסך כבוי או האפליקציה ממוזערת.
 * ההתראה מראה את הזמן שעבר מתחילת הרכיבה (שעון רץ, כמו טיימר) וכפתור "⏹ סיום".
 * כל נקודה נכתבת ל-files/track/<יום לפי שעון ישראל>.jsonl, והאפליקציה קוראת אותן (Phone.trackRead).
 * עמידה במקום (בתוך 50 מ׳): אחרי שעתיים התראה "להפסיק?", ואחרי עוד שעה הרכיבה נעצרת לבד (בקשת נדב, 7.12.2026).
 * כשהרכיבה נעצרת כאן (כפתור או עצירה אוטומטית) נכתב files/track/stopped.json, והאפליקציה סוגרת את הרכיבה בפתיחה הבאה.
 * השהייה (7.12.2026): מהאפליקציה (cfg.pausedAt, cfg.pauses, cfg.pv) או מכפתור בהתראה. בזמן השהייה לא נשמרות נקודות,
 * השעון בהתראה עוצר, והזמן המושהה לא נספר. המצב נכתב ל-files/track/pause.json, והאפליקציה קוראת אותו.
 * ניווט לפי תוכנית (7.12.2026): cfg.route = נקודות המסלול [[lat,lon],...], cfg.routeName. גם כשהמסך כבוי:
 * ההתראה מראה אחוז והמרחק שנשאר, סטייה של יותר מ-60 מ׳ במשך 20 שניות = התראה עם רטט והקראה, וגם "חזרת למסלול" ו"הגעת".
 * כשהאפליקציה על המסך היא מתריעה בעצמה, ולכן כאן שותקים.
 * שום דבר לא יוצא מהטלפון.
 */
public class LocationService extends Service {
    static volatile boolean running = false;
    static final int NOTIF_ID = 7201, ASK_ID = 7203;
    static final long IDLE_ASK = 2 * 3600_000L, IDLE_STOP = 3600_000L;
    FusedLocationProviderClient fused;
    LocationCallback cb;
    JSONObject cfg = new JSONObject();
    long gpsMs = 2000, stillGpsMs = 10000, curMs = 0, since = 0; float minM = 0;
    final ArrayDeque<double[]> recent = new ArrayDeque<>();   // {t, lat, lon, alt}
    double[] anchor = null; long movedAt = 0, askedAt = 0;
    final android.os.Handler h = new android.os.Handler(Looper.getMainLooper());
    // ניווט
    long pausedAt = 0, pv = 0; org.json.JSONArray pauses = new org.json.JSONArray();
    double[][] route = null; double[] cum = null; String routeName = ""; int rk = 0; long offSince = 0; boolean offAlerted = false, arrived = false, joined = false; long lastNotif = 0;
    static final int NAV_ID = 7207;
    android.speech.tts.TextToSpeech tts; boolean ttsReady = false;
    final Runnable idleTick = new Runnable() { @Override public void run() { idleCheck(); h.postDelayed(this, 60_000); } };
    // השהייה אוטומטית (בקשת נדב 8.12.2026): חצי דקה בלי תנועה ← השהייה וקול "השהייה". זזים שוב (20 מ׳ או מהירות) ← "המשך". כמו ליבה.AUTO_PAUSE
    boolean voice = true, autoPause = true, autoPaused = false; long stillSince = 0; double[] stillAt = null;
    final ArrayDeque<double[]> stillWin = new ArrayDeque<>();   // {t, lat, lon} של 30 השניות האחרונות
    android.os.PowerManager.WakeLock wake;   // המעבד ער בזמן רכיבה, כדי שהמיקום יגיע גם כשהמסך כבוי (18.12.2026)
    final Runnable pauseTick = new Runnable() { @Override public void run() { autoPauseCheck(); h.postDelayed(this, 2_000); } };
    // עצירה מהירה (בקשת נדב 21.12.2026: "לא מרוצה מהזמן שהוא מבין שעצרתי"): מהירות GPS מתחת ל-1 מ׳/ש׳ במשך 6 שניות,
    // או בלי מהירות: 10 שניות בתוך 15 מ׳. ההפסקה מתחילה מרגע העצירה
    static final long STOP_SPD_MS = 6_000, STOP_POS_MS = 10_000; long slowSince = 0;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent != null ? intent.getAction() : null;
        if ("stop".equals(act)) { finish("button"); return START_NOT_STICKY; }
        if ("keep".equals(act)) { movedAt = System.currentTimeMillis(); askedAt = 0; cancelAsk(); return START_STICKY; }
        if ("pause".equals(act) || "resume".equals(act)) { boolean on = "pause".equals(act); setPause(on, System.currentTimeMillis()); autoPaused = false; savePause(); startFg(); word(on ? "השהייה" : "המשך"); return START_STICKY; }
        try { if (intent != null && intent.getStringExtra("cfg") != null) cfg = new JSONObject(intent.getStringExtra("cfg")); } catch (Exception ignored) { }
        voice = cfg.optBoolean("voice", true); autoPause = cfg.optBoolean("autoPause", true); navVoice = cfg.optBoolean("navVoice", true);
        gpsMs = cfg.optLong("gpsMs", 2000); stillGpsMs = cfg.optLong("stillGpsMs", 10000); minM = (float) cfg.optDouble("gpsMinM", 0);
        since = cfg.optLong("since", since > 0 ? since : System.currentTimeMillis());
        loadRoute();
        // השהייה מהאפליקציה: רק אם היא חדשה ממה שכבר ידוע כאן
        if (cfg.has("pv") && cfg.optLong("pv", 0) >= pv) {
            pv = cfg.optLong("pv", 0); pausedAt = cfg.optLong("pausedAt", 0); if (pausedAt == 0) autoPaused = false;
            org.json.JSONArray a = cfg.optJSONArray("pauses"); pauses = a != null ? a : new org.json.JSONArray();
            savePause();
        }
        if (movedAt == 0) movedAt = System.currentTimeMillis();
        new File(new File(getFilesDir(), "track"), "stopped.json").delete();
        startFg();
        running = true;
        try { if (wake == null) { wake = ((android.os.PowerManager) getSystemService(Context.POWER_SERVICE)).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "bike:ride"); wake.setReferenceCounted(false); } if (!wake.isHeld()) wake.acquire(12 * 3600_000L); } catch (Exception ignored) { }
        if (fused == null) fused = LocationServices.getFusedLocationProviderClient(this);
        request(gpsMs);
        h.removeCallbacks(idleTick); h.postDelayed(idleTick, 60_000);
        if (stillSince == 0) stillSince = System.currentTimeMillis();
        h.removeCallbacks(pauseTick); h.postDelayed(pauseTick, 2_000);
        return START_STICKY;
    }

    PendingIntent self(String act, int code) {
        Intent i = new Intent(this, LocationService.class).setAction(act);
        return Build.VERSION.SDK_INT >= 26 ? PendingIntent.getForegroundService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    PendingIntent openApp() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 7202, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    void channels(NotificationManager nm) {
        if (Build.VERSION.SDK_INT < 26) return;
        if (nm.getNotificationChannel("track") == null) {
            NotificationChannel ch = new NotificationChannel("track", "רכיבה פעילה", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("הזמן שעבר מתחילת הרכיבה, כל עוד היא פועלת");
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel("nav") == null) {
            NotificationChannel ch = new NotificationChannel("nav", "ניווט לפי תוכנית", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("סטייה מהמסלול והגעה, גם כשהמסך כבוי");
            ch.enableVibration(true); ch.setVibrationPattern(new long[]{0, 300, 150, 300});
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel("idle") == null) {
            NotificationChannel ch = new NotificationChannel("idle", "רכיבה בלי תנועה", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("שאלה אם להפסיק כשלא זזים שעתיים, והודעה כשהרכיבה נעצרה לבד");
            nm.createNotificationChannel(ch);
        }
    }

    void startFg() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        channels(nm);
        long now = System.currentTimeMillis();
        boolean paused = pausedAt != 0;
        long act = Math.max(0, now - since - pausedMs(now));
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, "track")
                .setSmallIcon(R.drawable.ic_stat_notify).setColor(0xFF1565C0)
                .setContentTitle(paused ? "⏸ מושהה · " + String.format(Locale.US, "%d:%02d:%02d", act / 3600000, act / 60000 % 60, act / 1000 % 60) : cfg.optString("title", "🚴 רכיבה פעילה"))
                .setContentText(navText())
                .addAction(0, paused ? "▶ המשך" : "⏸ השהייה", self(paused ? "resume" : "pause", paused ? 7209 : 7208))
                .addAction(0, "⏹ סיום", self("stop", 7204))
                .setOngoing(true).setContentIntent(openApp()).setOnlyAlertOnce(true);
        // השעון רץ מתחילת הרכיבה פחות הזמן המושהה. בהשהייה הוא עוצר
        if (paused) b.setShowWhen(false); else b.setWhen(now - act).setShowWhen(true).setUsesChronometer(true);
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        else startForeground(NOTIF_ID, n);
    }

    void setPause(boolean on, long now) {
        if (on && pausedAt == 0) pausedAt = now;
        else if (!on && pausedAt != 0) { pauses.put(new org.json.JSONArray().put(pausedAt).put(now)); pausedAt = 0; movedAt = now; stillSince = now; slowSince = 0; stillAt = null; stillWin.clear(); }
        pv = now;
    }
    void savePause() {
        try {
            File d = new File(getFilesDir(), "track"); d.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(d, "pause.json"))) {
                out.write(new JSONObject().put("v", pv).put("pausedAt", pausedAt).put("auto", autoPaused).put("pauses", pauses).toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }
    long pausedMs(long now) {
        long t = pausedAt != 0 ? now - pausedAt : 0;
        for (int i = 0; i < pauses.length(); i++) { org.json.JSONArray q = pauses.optJSONArray(i); if (q != null) t += q.optLong(1) - q.optLong(0); }
        return t;
    }
    void loadRoute() {
        org.json.JSONArray a = cfg.optJSONArray("route");
        String nm = cfg.optString("routeName", "");
        if (a == null || a.length() < 2) { route = null; cum = null; return; }
        if (route != null && nm.equals(routeName) && a.length() == route.length && cfg.optLong("routeAt", 0) == routeAt) return;   // אותו מסלול: לא מתחילים מחדש
        routeAt = cfg.optLong("routeAt", 0);
        route = new double[a.length()][]; cum = new double[a.length()];
        for (int i = 0; i < a.length(); i++) { org.json.JSONArray q = a.optJSONArray(i); route[i] = new double[]{q.optDouble(0), q.optDouble(1)}; cum[i] = i == 0 ? 0 : cum[i - 1] + dist(route[i - 1][0], route[i - 1][1], route[i][0], route[i][1]); }
        routeName = nm; rk = cfg.optInt("routeK", 0); offSince = 0; offAlerted = false; arrived = false; joined = rk > 0 || cfg.optBoolean("joined", false);   // בדרך להתחלה: לא "סטייה" (9.12.2026). מסלול מחושב מחדש: כבר עליו
        navTrail.clear(); turnNext = 0;
        org.json.JSONArray tu = cfg.optJSONArray("turns"); int n = tu == null ? 0 : tu.length();
        turnsAt = new double[n]; turnsTxt = new String[n];
        for (int i = 0; i < n; i++) { org.json.JSONArray q = tu.optJSONArray(i); turnsAt[i] = q == null ? 0 : q.optDouble(0); turnsTxt[i] = q == null ? "" : q.optString(1, ""); }
    }
    // הנחיות קוליות ברקע (בקשת נדב 12.12.2026): "שמאלה ל-16" כ-60 מ׳ לפני הפנייה, רק כשהאפליקציה לא על המסך (על המסך: הדף אומר)
    double[] turnsAt = new double[0]; String[] turnsTxt = new String[0]; int turnNext = 0; boolean navVoice = true;
    // הכיוון שלי ב-20 השניות האחרונות {t, lat, lon}: מצטרפים למסלול רק בכיוון שלו (בקשת נדב 12.12.2026)
    final ArrayDeque<double[]> navTrail = new ArrayDeque<>();
    double myBearing() {
        double[] p = navTrail.peekLast(); if (p == null) return Double.NaN;
        for (double[] q : navTrail) if (dist(q[1], q[2], p[1], p[2]) >= 8) return bearing(q[1], q[2], p[1], p[2]);
        return Double.NaN;
    }
    /** הכיוון ב-8 השניות האחרונות (לפחות 8 מ׳), כדי לזהות מהר יציאה מהמסלול או נסיעה במקביל אליו */
    double recentBearing(long now) {
        double[] p = navTrail.peekLast(); if (p == null) return Double.NaN;
        for (double[] q : navTrail) if (now - q[0] <= 8_000 && dist(q[1], q[2], p[1], p[2]) >= 8) return bearing(q[1], q[2], p[1], p[2]);
        return Double.NaN;
    }
    static double bearing(double la1, double lo1, double la2, double lo2) {
        double k = Math.cos(Math.toRadians(la1));
        return (Math.toDegrees(Math.atan2((lo2 - lo1) * k, la2 - la1)) + 360) % 360;
    }
    static double angDiff(double a, double b) { double d = Math.abs(a - b) % 360; return d > 180 ? 360 - d : d; }
    long routeAt = 0, backAt = 0;
    // סטייה (18.12.2026): 35 מ׳ במשך 8 שניות, כמו ליבה.navUpdate (היה 60 מ׳ ו-20 שניות). אחרי "חזרה": זמן כפול
    static final double OFF_M = 35; static final long OFF_SEC = 8_000;
    /** המרחק מהקטע i..i+1 במסלול (במטרים) */
    double segDist(double lat, double lon, int i) {
        if (i >= route.length - 1) return dist(lat, lon, route[i][0], route[i][1]);
        double k = Math.cos(Math.toRadians(lat)), ax = route[i][1] * k, ay = route[i][0], bx = route[i + 1][1] * k, by = route[i + 1][0], px = lon * k, py = lat;
        double dx = bx - ax, dy = by - ay, L = dx * dx + dy * dy, f = L == 0 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / L));
        return dist(lat, lon, ay + dy * f, (ax + dx * f) / k);
    }
    /** נקודה חדשה: איפה אני על המסלול (מחפשים קדימה, ואם רחוק מכל ההמשך: בכל המסלול) */
    void navPoint(double lat, double lon) {
        if (route == null) return;
        // המרחק לקטע בין שתי נקודות במסלול, ולא לנקודה עצמה (בקשת נדב 18.12.2026: סטייה בזמן ובלי קפיצות)
        int best = -1; double bd = Double.MAX_VALUE;
        int end = Math.min(route.length - 1, rk + 80);
        for (int i = rk; i <= end; i++) { double d = segDist(lat, lon, i); if (d < bd - 3) { bd = d; best = i; } }
        if (bd > OFF_M) for (int i = 0; i < route.length; i++) { double d = segDist(lat, lon, i); if (d < OFF_M && d < bd) { bd = d; best = i; } }
        long now = System.currentTimeMillis();
        navTrail.addLast(new double[]{now, lat, lon}); while (navTrail.size() > 1 && now - navTrail.peekFirst()[0] > 20_000) navTrail.pollFirst();
        // הצטרפות ראשונה: עד 25 מ׳ ובכיוון המסלול (בלי כיוון: רק בנקודת ההתחלה), כמו ליבה.navUpdate
        if (!joined && best >= 0) {
            double hd = myBearing(); int b2 = Math.min(route.length - 1, best + 1), b1 = b2 == best ? Math.max(0, best - 1) : best;
            double rh = bearing(route[b1][0], route[b1][1], route[b2][0], route[b2][1]);
            boolean ok = bd <= 25 && (Double.isNaN(hd) ? bd <= 12 : angDiff(hd, rh) <= 70);
            if (!ok) bd = Math.max(bd, 61);
        }
        // במקביל לדרך (בקשת נדב 21.12.2026: "אם אני הולך במקביל לאותו ציר זה תקין"): עד 60 מ׳ ובאותו כיוון = לא סטייה.
        // פונה ממנה (יותר מ-50°): סטייה כבר מ-25 מ׳ אחרי 4 שניות ("אמר סטייה רק 150 מטר מהירידה")
        double rhd = Double.NaN, hdNow = recentBearing(now);
        if (best >= 0) { int c2 = Math.min(route.length - 1, best + 1), c1 = c2 == best ? Math.max(0, best - 1) : best; rhd = bearing(route[c1][0], route[c1][1], route[c2][0], route[c2][1]); }
        boolean parallel = joined && !Double.isNaN(hdNow) && !Double.isNaN(rhd) && bd <= 60 && angDiff(hdNow, rhd) <= 30;
        boolean diverge = joined && !Double.isNaN(hdNow) && !Double.isNaN(rhd) && angDiff(hdNow, rhd) > 50 && now - backAt >= 30_000;   // מיד אחרי "חזרה": בלי קיצור
        double thr = diverge ? 25 : OFF_M;
        boolean off = !parallel && bd > (offAlerted ? thr * 0.7 : thr);   // חזרה רק כשממש קרוב, כדי שרעש לא יקפיץ סטייה-חזרה
        if (!off) joined = true;
        if (off && !joined) { offSince = 0; }
        else if (!off) { rk = best; if (offAlerted) { say("⚠️", "חזרת למסלול", false, "חזרה"); backAt = now; } offSince = 0; offAlerted = false; }
        else { if (offSince == 0) offSince = now; else if (!offAlerted && now - offSince >= (now - backAt < 30_000 ? 2 : 1) * (diverge ? 4_000 : OFF_SEC)) { offAlerted = true; buzz(); say("⚠️ סטית מהמסלול", "", false, "סטייה"); } }   // סטייה: בלי התראה, רק רטט והקראה (בקשת נדב 13.12.2026)
        double total = cum[cum.length - 1], done = cum[rk];
        if (joined && !off) {
            while (turnNext < turnsAt.length && turnsAt[turnNext] < done - 5) turnNext++;   // פניות שכבר עברו
            if (turnNext < turnsAt.length && turnsAt[turnNext] - done <= 60) { String t = turnsTxt[turnNext++]; if (!MainActivity.visible && navVoice && pausedAt == 0) word(t); }
        }
        if (!arrived && !off && total - done < 30) { arrived = true; say("🏁 הגעת", routeName, true, "הגעת"); }
        if (now - lastNotif > 10_000) { lastNotif = now; startFg(); }
    }
    String navText() {
        if (route == null) return "המיקום נשאר בטלפון";
        double total = cum[cum.length - 1], done = cum[rk];
        if (!joined) return "🧭 " + routeName + " · בדרך לתחילת המסלול";
        return "🧭 " + routeName + " · " + Math.round(100 * done / Math.max(1, total)) + "% · עוד " + String.format(Locale.US, "%.1f", (total - done) / 1000) + " ק״מ" + (offAlerted ? " · ⚠️ מחוץ למסלול" : "");
    }
    void say(String title, String text, boolean loud, String w) {
        if (MainActivity.visible) return;
        NotificationManager nm = getSystemService(NotificationManager.class); channels(nm);
        if (loud) {
            nm.notify(NAV_ID, new NotificationCompat.Builder(this, "nav").setSmallIcon(R.drawable.ic_stat_notify).setColor(0xFF1565C0)
                    .setContentTitle(title).setContentText(text).setVibrate(new long[]{0, 300, 150, 300})
                    .setContentIntent(openApp()).setAutoCancel(true).build());
        } else nm.cancel(NAV_ID);
        word(w);
    }

    void buzz() {
        if (MainActivity.visible) return;
        try { android.os.Vibrator v = (android.os.Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(android.os.VibrationEffect.createWaveform(new long[]{0, 300, 150, 300}, -1)); } catch (Exception e) {}
    }
    void idleCheck() {
        long now = System.currentTimeMillis();
        if (now - movedAt >= IDLE_ASK + IDLE_STOP) { finish("idle"); return; }
        if (now - movedAt >= IDLE_ASK && askedAt == 0) {
            askedAt = now;
            NotificationManager nm = getSystemService(NotificationManager.class); channels(nm);
            nm.notify(ASK_ID, new NotificationCompat.Builder(this, "idle")
                    .setSmallIcon(R.drawable.ic_stat_notify).setColor(0xFF1565C0)
                    .setContentTitle("🚴 לא זזת כבר שעתיים").setContentText("להפסיק את הרכיבה? אם לא תענה, היא תיעצר לבד בעוד שעה")
                    .setStyle(new NotificationCompat.BigTextStyle().bigText("להפסיק את הרכיבה? אם לא תענה, היא תיעצר לבד בעוד שעה"))
                    .addAction(0, "⏹ להפסיק", self("stop", 7205)).addAction(0, "ממשיך לרכוב", self("keep", 7206))
                    .setContentIntent(openApp()).setAutoCancel(true).build());
        }
    }
    void cancelAsk() { getSystemService(NotificationManager.class).cancel(ASK_ID); }

    /** סיום מכאן (כפתור בהתראה או עצירה אוטומטית): נרשם לאפליקציה, והשירות נסגר */
    void finish(String why) {
        try {
            File d = new File(getFilesDir(), "track"); d.mkdirs();
            long at = "idle".equals(why) ? movedAt : System.currentTimeMillis();   // עצירה אוטומטית: הרכיבה הסתיימה כשהפסקת לזוז
            try (FileOutputStream out = new FileOutputStream(new File(d, "stopped.json"))) {
                out.write(new JSONObject().put("at", at).put("why", why).toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
        cancelAsk();
        if ("idle".equals(why)) {
            NotificationManager nm = getSystemService(NotificationManager.class); channels(nm);
            nm.notify(ASK_ID, new NotificationCompat.Builder(this, "idle")
                    .setSmallIcon(R.drawable.ic_stat_notify).setColor(0xFF1565C0)
                    .setContentTitle("⏹ הרכיבה נעצרה").setContentText("3 שעות בלי תנועה. הרכיבה נשמרה עד הרגע שעצרת")
                    .setContentIntent(openApp()).setAutoCancel(true).build());
        }
        stopForeground(true);
        stopSelf();
    }

    void request(long ms) {
        if (ms == curMs && cb != null) return;
        if (cb != null) fused.removeLocationUpdates(cb);
        curMs = ms;
        LocationRequest req = new LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, ms)
                .setMinUpdateIntervalMillis(Math.max(500, ms / 2)).setMinUpdateDistanceMeters(minM).build();
        cb = new LocationCallback() {
            @Override public void onLocationResult(LocationResult r) { for (Location l : r.getLocations()) onPoint(l); }
        };
        try { fused.requestLocationUpdates(req, cb, Looper.getMainLooper()); } catch (SecurityException e) { stopSelf(); }
    }

    static String day(long t) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("Asia/Jerusalem"));
        return f.format(new Date(t));
    }

    /** חצי דקה בלי תנועה: השהייה אוטומטית. תנועה = נקודה מדויקת שרחוקה 25 מ׳ ומעלה מאחת הנקודות של 30 השניות האחרונות, או מהירות מעל 2.5 מ׳/ש׳.
     *  (בקשת נדב 18.12.2026: "עוצר וזה לא קרה". קודם כל קפיצת GPS של 15 מ׳ ברמזור התחילה את הספירה מחדש) */
    void autoPauseCheck() {
        long now = System.currentTimeMillis();
        if (!autoPause || pausedAt != 0) return;
        boolean slow = slowSince != 0 && now - slowSince >= STOP_SPD_MS, still = stillSince != 0 && now - stillSince >= STOP_POS_MS;
        if (!slow && !still) return;
        // ההפסקה מתחילה כשעצרתי (בקשת נדב 18.12.2026): זמן העמידה נגזר מהרכיבה, עד ההמשך
        long from = slow && still ? Math.min(slowSince, stillSince) : slow ? slowSince : stillSince;
        setPause(true, Math.max(since, from)); pv = now; autoPaused = true; savePause(); startFg(); word("השהייה");
    }
    /** מילה אחת בקול (אם הקול דלוק בהגדרות). גם כשהאפליקציה פתוחה: ההשהייה האוטומטית קורית כאן */
    void word(String w) {
        if (!voice) return;
        Speech.say(this, w);   // קצב רגיל, ניקוד, בלי לעצור מוזיקה (8.12.2026)
    }

    void onPoint(Location l) {
        boolean good = !l.hasAccuracy() || l.getAccuracy() <= 40;
        // תנועה לעניין ההשהייה האוטומטית: 15 מ׳ מהמקום שבו עמדתי, או מהירות מעל 1.5 מ׳/ש׳
        if (good) {
            long nowMs = System.currentTimeMillis();
            boolean fast = l.hasSpeed() && l.getSpeed() > 2.5f, precise = !l.hasAccuracy() || l.getAccuracy() <= 20;
            if (stillAt == null) stillAt = new double[]{l.getLatitude(), l.getLongitude()};
            double dm = dist(stillAt[0], stillAt[1], l.getLatitude(), l.getLongitude());
            if (pausedAt != 0 && autoPaused && ((dm > 25 && precise) || (l.hasSpeed() && l.getSpeed() > 2.5f))) {
                slowSince = 0;
                setPause(false, nowMs); autoPaused = false; savePause(); startFg(); word("המשך");
            } else if (pausedAt == 0) {
                double far = 0; for (double[] q : stillWin) far = Math.max(far, dist(q[1], q[2], l.getLatitude(), l.getLongitude()));
                if (fast || (precise && far > 15)) { stillSince = nowMs; }
                if (l.hasSpeed()) { if (l.getSpeed() < 1f) { if (slowSince == 0) slowSince = nowMs; } else slowSince = 0; }
                stillAt = new double[]{l.getLatitude(), l.getLongitude()};
                stillWin.addLast(new double[]{nowMs, l.getLatitude(), l.getLongitude()});
                while (!stillWin.isEmpty() && stillWin.peekFirst()[0] < nowMs - STOP_POS_MS) stillWin.pollFirst();
            }
        }
        if (pausedAt != 0) return;   // מושהה: לא שומרים ולא עוקבים
        long t = l.getTime();
        try {
            JSONObject p = new JSONObject();
            p.put("t", t); p.put("lat", round(l.getLatitude(), 6)); p.put("lon", round(l.getLongitude(), 6));
            if (l.hasAltitude()) p.put("alt", round(l.getAltitude(), 1));
            if (l.hasAccuracy()) p.put("acc", round(l.getAccuracy(), 1));
            if (l.hasSpeed()) p.put("spd", round(l.getSpeed(), 2));
            File d = new File(getFilesDir(), "track"); d.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(d, day(t) + ".jsonl"), true)) {
                out.write((p.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
        // תזוזה: יותר מ-50 מ׳ מהנקודה שבה עמדת (נקודה לא מדויקת, מעל 40 מ׳, לא נחשבת)
        if (!l.hasAccuracy() || l.getAccuracy() <= 40) {
            if (anchor == null || dist(anchor[0], anchor[1], l.getLatitude(), l.getLongitude()) > 50) {
                anchor = new double[]{l.getLatitude(), l.getLongitude()}; movedAt = System.currentTimeMillis();
                if (askedAt != 0) { askedAt = 0; cancelAsk(); }
            }
        }
        if (!l.hasAccuracy() || l.getAccuracy() <= 40) navPoint(l.getLatitude(), l.getLongitude());
        recent.addLast(new double[]{t, l.getLatitude(), l.getLongitude(), l.hasAltitude() ? l.getAltitude() : Double.NaN});
        while (!recent.isEmpty() && recent.peekFirst()[0] < t - 180_000) recent.pollFirst();
        // עמידה ממושכת (3 דקות בתוך 20 מ׳): GPS לאט. תזוזה: חוזרים לקצב הרגיל
        boolean still = recent.size() > 2 && recent.peekFirst()[0] < t - 170_000 && maxMove() < 20;
        request(still ? stillGpsMs : gpsMs);
    }

    double maxMove() {
        double[] a = recent.peekLast(); double m = 0;
        for (double[] b : recent) m = Math.max(m, dist(a[1], a[2], b[1], b[2]));
        return m;
    }

    static double dist(double a1, double o1, double a2, double o2) {
        double r = Math.PI / 180, x = (o2 - o1) * r * Math.cos((a1 + a2) / 2 * r), y = (a2 - a1) * r;
        return Math.sqrt(x * x + y * y) * 6371000;
    }
    static double round(double v, int d) { double m = Math.pow(10, d); return Math.round(v * m) / m; }

    @Override
    public void onDestroy() {
        running = false;
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Exception ignored) { }
        h.removeCallbacks(idleTick); h.removeCallbacks(pauseTick);
        if (tts != null) tts.shutdown();
        if (fused != null && cb != null) fused.removeLocationUpdates(cb);
        super.onDestroy();
    }
}
