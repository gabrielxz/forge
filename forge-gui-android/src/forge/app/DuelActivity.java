package forge.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.badlogic.gdx.Gdx;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import forge.Forge;
import forge.gamemodes.match.LotusDuel;

/**
 * Lotus Ledger duel entry point. The web app opens
 * {@code lotusforge://duel?o=<origin>&d=<duelId>&t=<token>&r=<return path>}; this
 * activity fetches both decks from {@code <origin>/api/duels/device} with the token,
 * brings Forge up in Classic mode, starts the match through {@link LotusDuel}, and
 * posts the result back to the same endpoint with the same token. The token is the
 * only credential: it is scoped to one duel, expires, and works for one result.
 */
public class DuelActivity extends Activity {
    private static final AtomicBoolean busy = new AtomicBoolean(false);

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handle(getIntent());
        finish();
    }

    @Override
    protected void onNewIntent(final Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
        finish();
    }

    private void handle(final Intent intent) {
        final Context app = getApplicationContext();
        final Uri u = intent == null ? null : intent.getData();
        if (u == null || !"lotusforge".equals(u.getScheme()) || !"duel".equals(u.getHost())) {
            return;
        }
        final String origin = trimSlash(u.getQueryParameter("o"));
        final String duel = u.getQueryParameter("d");
        final String token = u.getQueryParameter("t");
        final String back = u.getQueryParameter("r");
        final boolean auto = "1".equals(u.getQueryParameter("a"));
        if (!allowedOrigin(origin) || duel == null || !duel.matches("\\d+") || token == null || token.length() < 20) {
            toast(app, "This duel link is not valid.");
            return;
        }
        final String returnUrl = back != null && back.startsWith("/") && !back.startsWith("//") ? origin + back : origin + "/";
        if (!busy.compareAndSet(false, true)) {
            toast(app, "A Lotus Ledger duel is already being set up or played.");
            return;
        }
        // Forge must open in Classic mode; the property is read when Forge starts.
        System.setProperty("forge.selector", "Classic");
        final Intent main = new Intent(app, Main.class);
        main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(main);

        new Thread(() -> {
            try {
                run(app, origin, duel, token, returnUrl, auto);
            } catch (final Exception e) {
                e.printStackTrace();
                toast(app, "Could not start the duel: " + e.getMessage());
                busy.set(false);
            }
        }, "lotus-duel").start();
    }

    private static void run(final Context app, final String origin, final String duel, final String token, final String returnUrl, final boolean auto) throws IOException, JSONException {
        final File dir = new File(app.getFilesDir(), "lotus/" + duel);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        final String deviceUrl = origin + "/api/duels/device";
        final File saved = new File(dir, "duel-" + duel + ".json");
        if (saved.isFile()) {
            // A result from an earlier attempt that never reached the server: send it instead of replaying.
            post(app, deviceUrl, token, new String(Files.readAllBytes(saved.toPath()), StandardCharsets.UTF_8), returnUrl);
            busy.set(false);
            return;
        }

        final JSONObject h = new JSONObject(get(deviceUrl + "?duel=" + duel, token));
        if (h.optInt("duelId", -1) != Integer.parseInt(duel)) {
            throw new IOException("the handoff belongs to a different duel");
        }
        final JSONObject human = h.getJSONObject("human");
        final JSONObject ai = h.getJSONObject("ai");
        final File humanDck = new File(dir, "human.dck");
        final File aiDck = new File(dir, "ai.dck");
        Files.write(humanDck.toPath(), human.getString("dck").getBytes(StandardCharsets.UTF_8));
        Files.write(aiDck.toPath(), ai.getString("dck").getBytes(StandardCharsets.UTF_8));

        final List<String> args = new ArrayList<>();
        args.add("duel");
        add(args, "-id", duel);
        add(args, "-h", humanDck.getAbsolutePath());
        add(args, "-a", aiDck.getAbsolutePath());
        add(args, "-o", dir.getAbsolutePath());
        add(args, "-n", ai.optString("name", "Opponent"));
        add(args, "-p", ai.optString("profile", "Default"));
        add(args, "-m", String.valueOf(h.optInt("games", 1)));
        if (h.optBoolean("manaBurn", false)) {
            args.add("-manaburn");
        }
        if (auto) {
            args.add("-auto");
        }
        if (!LotusDuel.parse(args.toArray(new String[0]))) {
            throw new IOException("bad duel arguments");
        }
        LotusDuel.setResultListener(json -> new Thread(() -> {
            post(app, deviceUrl, token, json, returnUrl);
            busy.set(false);
        }, "lotus-result").start());

        waitForForge();
        LotusDuel.start(() -> { });
    }

    /** Waits until Forge has loaded its card database and shown its home screen. */
    private static void waitForForge() {
        final AtomicBoolean ready = new AtomicBoolean(false);
        while (!ready.get()) {
            sleep(500);
            if (Gdx.app == null) {
                continue;
            }
            // Forge's classes touch Gdx state when they load, so the check runs on the Gdx thread.
            Gdx.app.postRunnable(() -> {
                if (Forge.afterDBloaded && Forge.safeToClose && Forge.getCurrentScreen() != null) {
                    ready.set(true);
                }
            });
        }
        sleep(2000); // let the opening transition finish
    }

    /** Posts the result with a few retries; on success returns the player to the web app. */
    private static void post(final Context app, final String url, final String token, final String json, final String returnUrl) {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                final HttpURLConnection c = open(url, token);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(json.getBytes(StandardCharsets.UTF_8));
                }
                final int status = c.getResponseCode();
                final String body = read(status < 400 ? c.getInputStream() : c.getErrorStream());
                if (status < 300 || status == 409) {
                    // 409: the server already holds this duel's result.
                    toast(app, "Result sent to Lotus Ledger.");
                    sleep(4000);
                    final Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(returnUrl));
                    view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    app.startActivity(view);
                    return;
                }
                if (status < 500) {
                    toast(app, "Lotus Ledger refused the result (" + status + "): " + body);
                    return;
                }
            } catch (final IOException e) {
                e.printStackTrace();
            }
            sleep(3000L * (attempt + 1));
        }
        toast(app, "Could not reach Lotus Ledger. The result is kept on the phone; open the duel link again to resend it.");
    }

    private static String get(final String url, final String token) throws IOException {
        final HttpURLConnection c = open(url, token);
        final int status = c.getResponseCode();
        final String body = read(status < 400 ? c.getInputStream() : c.getErrorStream());
        if (status >= 300) {
            throw new IOException("Lotus Ledger answered " + status + ": " + body);
        }
        return body;
    }

    private static HttpURLConnection open(final String url, final String token) throws IOException {
        final HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        return c;
    }

    private static String read(final InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try (InputStream s = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            final byte[] buf = new byte[8192];
            for (int n; (n = s.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** HTTPS anywhere; plain HTTP only to this phone itself, which `adb reverse` maps to a development server. */
    private static boolean allowedOrigin(final String origin) {
        if (origin == null) {
            return false;
        }
        final Uri o = Uri.parse(origin);
        if ("https".equals(o.getScheme()) && o.getHost() != null) {
            return true;
        }
        return "http".equals(o.getScheme()) && ("localhost".equals(o.getHost()) || "127.0.0.1".equals(o.getHost()));
    }

    private static String trimSlash(final String s) {
        return s == null ? null : s.replaceAll("/+$", "");
    }

    private static void add(final List<String> args, final String key, final String value) {
        args.add(key);
        args.add(value);
    }

    private static void toast(final Context app, final String message) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app, message, Toast.LENGTH_LONG).show());
    }

    private static void sleep(final long ms) {
        try {
            Thread.sleep(ms);
        } catch (final InterruptedException ignored) {
        }
    }
}
