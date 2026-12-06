package de.cleanhome.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Spotify Web API: zeigt, was auf deinem Spotify-Konto gerade laeuft - egal ob auf dem Stick,
 * dem Handy oder dem PC (Spotify Connect). Anmeldung einmalig per Handy (PKCE, ohne Geheimnis).
 *
 * Ablauf: Handy-Seite -> Spotify-Login -> Weiterleitungsseite (docs/spotify.html auf GitHub)
 * -> zurueck an den Stick (http://<ip>:8080/spotify-cb) -> Stick tauscht den Code gegen Tokens.
 */
final class SpotifyApi {
    private SpotifyApi() { }

    private static final String TAG = "CleanHomeSpotify";
    static final String REDIRECT = "https://raw.githack.com/zcrowdd/cleanhometv/main/docs/spotify.html";
    private static final String SCOPES = "user-read-playback-state user-read-currently-playing user-modify-playback-state";
    private static final String P = "cleanhome";

    /** Was gerade auf dem Konto laeuft. */
    static final class State {
        String title = "", artist = "", device = "", deviceType = "", img = "";
        boolean playing;
        long prog, dur, at;   // at = elapsedRealtime der Messung
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(P, Context.MODE_PRIVATE); }

    static boolean connected(Context c) { return !prefs(c).getString("sp_refresh", "").isEmpty(); }
    static String clientId(Context c) { return prefs(c).getString("sp_client", ""); }

    static void disconnect(Context c) {
        prefs(c).edit().remove("sp_refresh").remove("sp_access").remove("sp_exp").apply();
    }

    /** Anmelde-Link fuers Handy bauen (Client-ID merken, PKCE-Schluessel erzeugen). */
    static String authUrl(Context c, String clientId, String host) throws Exception {
        clientId = clientId.trim();
        byte[] rnd = new byte[48];
        new SecureRandom().nextBytes(rnd);
        String verifier = b64(rnd);
        String challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        byte[] n = new byte[12];
        new SecureRandom().nextBytes(n);
        String state = host + "~" + b64(n);
        prefs(c).edit().putString("sp_client", clientId).putString("sp_verifier", verifier).putString("sp_state", state).apply();
        return "https://accounts.spotify.com/authorize?response_type=code"
                + "&client_id=" + enc(clientId)
                + "&scope=" + enc(SCOPES)
                + "&redirect_uri=" + enc(REDIRECT)
                + "&code_challenge_method=S256&code_challenge=" + challenge
                + "&state=" + enc(state);
    }

    /** Rueckkehr vom Spotify-Login. Liefert null bei Erfolg, sonst eine Fehlermeldung. */
    static String finish(Context c, String code, String state, String error) {
        SharedPreferences p = prefs(c);
        if (error != null && !error.isEmpty()) return "Spotify hat abgelehnt: " + error;
        if (code == null || code.isEmpty()) return "Kein Code von Spotify erhalten";
        if (state == null || !state.equals(p.getString("sp_state", null))) return "Anmeldung abgelaufen – bitte noch einmal starten";
        try {
            JSONObject j = token(c, "grant_type=authorization_code&code=" + enc(code)
                    + "&redirect_uri=" + enc(REDIRECT)
                    + "&client_id=" + enc(clientId(c))
                    + "&code_verifier=" + enc(p.getString("sp_verifier", "")));
            if (j == null) return "Spotify hat den Code nicht angenommen";
            p.edit().remove("sp_state").remove("sp_verifier").apply();
            return null;
        } catch (Exception e) {
            return "Fehler: " + e.getMessage();
        }
    }

    private static JSONObject token(Context c, String body) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL("https://accounts.spotify.com/api/token").openConnection();
        h.setConnectTimeout(6000);
        h.setReadTimeout(8000);
        h.setRequestMethod("POST");
        h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try (OutputStream o = h.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
        int rc = h.getResponseCode();
        String txt = read(rc < 400 ? h.getInputStream() : h.getErrorStream());
        h.disconnect();
        if (rc != 200) {
            Log.w(TAG, "Token " + rc + ": " + txt);
            if (rc == 400 && txt.contains("invalid_grant")) disconnect(c);   // Zugriff widerrufen
            return null;
        }
        JSONObject j = new JSONObject(txt);
        SharedPreferences.Editor e = prefs(c).edit()
                .putString("sp_access", j.optString("access_token"))
                .putLong("sp_exp", System.currentTimeMillis() + j.optLong("expires_in", 3600) * 1000L - 60_000L);
        String rt = j.optString("refresh_token", "");
        if (!rt.isEmpty()) e.putString("sp_refresh", rt);
        e.apply();
        return j;
    }

    private static String access(Context c) throws Exception {
        SharedPreferences p = prefs(c);
        String a = p.getString("sp_access", "");
        if (!a.isEmpty() && System.currentTimeMillis() < p.getLong("sp_exp", 0)) return a;
        String rt = p.getString("sp_refresh", "");
        if (rt.isEmpty()) return null;
        JSONObject j = token(c, "grant_type=refresh_token&refresh_token=" + enc(rt) + "&client_id=" + enc(clientId(c)));
        return j == null ? null : j.optString("access_token");
    }

    /** Aktueller Stand (null = nichts aktiv / nicht verbunden / Fehler). Im Hintergrund-Thread aufrufen. */
    static State now(Context c) {
        try {
            String a = access(c);
            if (a == null) return null;
            HttpURLConnection h = (HttpURLConnection) new URL("https://api.spotify.com/v1/me/player?additional_types=episode").openConnection();
            h.setConnectTimeout(5000);
            h.setReadTimeout(6000);
            h.setRequestProperty("Authorization", "Bearer " + a);
            int rc = h.getResponseCode();
            if (rc == 401) prefs(c).edit().remove("sp_access").apply();
            if (rc != 200) { h.disconnect(); return null; }   // 204 = gerade nichts aktiv
            String txt = read(h.getInputStream());
            h.disconnect();
            JSONObject j = new JSONObject(txt);
            JSONObject item = j.optJSONObject("item");
            if (item == null) return null;
            State s = new State();
            s.at = android.os.SystemClock.elapsedRealtime();
            s.playing = j.optBoolean("is_playing");
            s.prog = j.optLong("progress_ms");
            s.dur = item.optLong("duration_ms");
            s.title = item.optString("name");
            JSONObject dev = j.optJSONObject("device");
            if (dev != null) { s.device = dev.optString("name"); s.deviceType = dev.optString("type"); }
            JSONArray artists = item.optJSONArray("artists");
            JSONArray images = null;
            if (artists != null) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < artists.length(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(artists.optJSONObject(i).optString("name"));
                }
                s.artist = sb.toString();
                JSONObject album = item.optJSONObject("album");
                if (album != null) images = album.optJSONArray("images");
            } else {                                                        // Podcast-Folge
                JSONObject show = item.optJSONObject("show");
                if (show != null) { s.artist = show.optString("name"); images = show.optJSONArray("images"); }
                if (images == null || images.length() == 0) images = item.optJSONArray("images");
            }
            if (images != null && images.length() > 0) {
                // mittlere Groesse (meist 300 px) reicht fuer die Karte
                JSONObject im = images.optJSONObject(Math.min(1, images.length() - 1));
                s.img = im.optString("url");
            }
            return s;
        } catch (Exception e) {
            Log.w(TAG, "Abfrage fehlgeschlagen", e);
            return null;
        }
    }

    /** Steuern: "play", "pause", "next", "previous". Im Hintergrund-Thread aufrufen. */
    static boolean control(Context c, String cmd) {
        try {
            String a = access(c);
            if (a == null) return false;
            boolean put = cmd.equals("play") || cmd.equals("pause");
            HttpURLConnection h = (HttpURLConnection) new URL("https://api.spotify.com/v1/me/player/" + cmd).openConnection();
            h.setConnectTimeout(5000);
            h.setReadTimeout(6000);
            h.setRequestMethod(put ? "PUT" : "POST");
            h.setRequestProperty("Authorization", "Bearer " + a);
            h.setDoOutput(true);
            h.setFixedLengthStreamingMode(0);
            h.getOutputStream().close();
            int rc = h.getResponseCode();
            h.disconnect();
            return rc >= 200 && rc < 300;
        } catch (Exception e) {
            return false;
        }
    }

    private static String lastImgUrl;
    private static Bitmap lastImg;

    static synchronized Bitmap image(String url) {
        if (url == null || url.isEmpty()) return null;
        if (url.equals(lastImgUrl)) return lastImg;
        try {
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(5000);
            h.setReadTimeout(8000);
            Bitmap b;
            try (InputStream in = h.getInputStream()) { b = BitmapFactory.decodeStream(in); }
            h.disconnect();
            if (b != null) { lastImgUrl = url; lastImg = b; }
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private static String read(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toString("UTF-8");
    }

    private static String b64(byte[] b) { return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING); }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8").replace("+", "%20"); } catch (Exception e) { return s; }
    }
}
