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
    double[][] route = null; double[] cum = null; String routeName = ""; int rk = 0; long offSince = 0; boolean offAlerted = false, arrived = false; long lastNotif = 0;
    static final int NAV_ID = 7207;
    android.speech.tts.TextToSpeech tts; boolean ttsReady = false;
    final Runnable idleTick = new Runnable() { @Override public void run() { idleCheck(); h.postDelayed(this, 60_000); } };
    // השהייה אוטומטית (בקשת נדב 8.12.2026): חצי דקה בלי תנועה ← השהייה וקול "השהייה". זזים שוב (20 מ׳ או מהירות) ← "המשך". כמו ליבה.AUTO_PAUSE
    boolean voice = true, autoPause = true, autoPaused = false; long stillSince = 0; double[] stillAt = null;
    final Runnable pauseTick = new Runnable() { @Override public void run() { autoPauseCheck(); h.postDelayed(this, 5_000); } };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent != null ? intent.getAction() : null;
        if ("stop".equals(act)) { finish("button"); return START_NOT_STICKY; }
        if ("keep".equals(act)) { movedAt = System.currentTimeMillis(); askedAt = 0; cancelAsk(); return START_STICKY; }
        if ("pause".equals(act) || "resume".equals(act)) { boolean on = "pause".equals(act); setPause(on, System.currentTimeMillis()); autoPaused = false; savePause(); startFg(); word(on ? "השהייה" : "המשך"); return START_STICKY; }
        try { if (intent != null && intent.getStringExtra("cfg") != null) cfg = new JSONObject(intent.getStringExtra("cfg")); } catch (Exception ignored) { }
        voice = cfg.optBoolean("voice", true); autoPause = cfg.optBoolean("autoPause", true);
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
        if (fused == null) fused = LocationServices.getFusedLocationProviderClient(this);
        request(gpsMs);
        h.removeCallbacks(idleTick); h.postDelayed(idleTick, 60_000);
        if (stillSince == 0) stillSince = System.currentTimeMillis();
        h.removeCallbacks(pauseTick); h.postDelayed(pauseTick, 5_000);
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
        else if (!on && pausedAt != 0) { pauses.put(new org.json.JSONArray().put(pausedAt).put(now)); pausedAt = 0; movedAt = now; stillSince = now; stillAt = null; }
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
        routeName = nm; rk = cfg.optInt("routeK", 0); offSince = 0; offAlerted = false; arrived = false;
    }
    long routeAt = 0;
    /** נקודה חדשה: איפה אני על המסלול (מחפשים קדימה, ואם רחוק מכל ההמשך: בכל המסלול) */
    void navPoint(double lat, double lon) {
        if (route == null) return;
        int best = -1; double bd = Double.MAX_VALUE;
        int end = Math.min(route.length - 1, rk + 80);
        for (int i = rk; i <= end; i++) { double d = dist(lat, lon, route[i][0], route[i][1]); if (d < bd - 3) { bd = d; best = i; } }
        if (bd > 60) for (int i = 0; i < route.length; i++) { double d = dist(lat, lon, route[i][0], route[i][1]); if (d < 60 && d < bd) { bd = d; best = i; } }
        long now = System.currentTimeMillis();
        boolean off = bd > 60;
        if (!off) { rk = best; if (offAlerted) say("⚠️", "חזרת למסלול", false, "חזרה"); offSince = 0; offAlerted = false; }
        else { if (offSince == 0) offSince = now; else if (!offAlerted && now - offSince >= 20_000) { offAlerted = true; say("⚠️ סטית מהמסלול", Math.round(bd) + " מ׳ מהמסלול של " + routeName, true, "סטייה"); } }
        double total = cum[cum.length - 1], done = cum[rk];
        if (!arrived && !off && total - done < 30) { arrived = true; say("🏁 הגעת", routeName, true, "הגעת"); }
        if (now - lastNotif > 10_000) { lastNotif = now; startFg(); }
    }
    String navText() {
        if (route == null) return "המיקום נשאר בטלפון";
        double total = cum[cum.length - 1], done = cum[rk];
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

    /** חצי דקה בלי תנועה (אין נקודה רחוקה מ-15 מ׳, ואין מהירות): השהייה אוטומטית */
    void autoPauseCheck() {
        long now = System.currentTimeMillis();
        if (!autoPause || pausedAt != 0 || stillSince == 0 || now - stillSince < 30_000) return;
        setPause(true, now); autoPaused = true; savePause(); startFg(); word("השהייה");
    }
    /** מילה אחת בקול (אם הקול דלוק בהגדרות). גם כשהאפליקציה פתוחה: ההשהייה האוטומטית קורית כאן */
    void word(String w) {
        if (!voice) return;
        if (tts == null) tts = new android.speech.tts.TextToSpeech(this, st -> { ttsReady = st == android.speech.tts.TextToSpeech.SUCCESS; if (ttsReady) { tts.setLanguage(new Locale("he", "IL")); tts.speak(w, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "w"); } });
        else if (ttsReady) tts.speak(w, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "w");
    }

    void onPoint(Location l) {
        boolean good = !l.hasAccuracy() || l.getAccuracy() <= 40;
        // תנועה לעניין ההשהייה האוטומטית: 15 מ׳ מהמקום שבו עמדתי, או מהירות מעל 1.5 מ׳/ש׳
        if (good) {
            boolean fast = l.hasSpeed() && l.getSpeed() > 1.5f;
            if (stillAt == null) stillAt = new double[]{l.getLatitude(), l.getLongitude()};
            double dm = dist(stillAt[0], stillAt[1], l.getLatitude(), l.getLongitude());
            if (pausedAt != 0 && autoPaused && (dm > 20 || (l.hasSpeed() && l.getSpeed() > 2.5f))) {
                setPause(false, System.currentTimeMillis()); autoPaused = false; savePause(); startFg(); word("המשך");
            } else if (pausedAt == 0 && (dm > 15 || fast)) { stillAt = new double[]{l.getLatitude(), l.getLongitude()}; stillSince = System.currentTimeMillis(); }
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
        h.removeCallbacks(idleTick); h.removeCallbacks(pauseTick);
        if (tts != null) tts.shutdown();
        if (fused != null && cb != null) fused.removeLocationUpdates(cb);
        super.onDestroy();
    }
}
