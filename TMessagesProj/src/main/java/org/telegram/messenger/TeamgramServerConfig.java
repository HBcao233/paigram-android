package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Resolves the current Teamgram MTProto tunnel from the stable Modal status endpoint.
 *
 * The raw TCP tunnel exposed by Modal changes its host:port whenever the container
 * is recycled, so the app refreshes it from the status JSON and applies the result
 * to datacenter 1 (the only datacenter used by Teamgram).
 */
public final class TeamgramServerConfig {

    public static final String STATUS_URL = "https://aowneitg7388--paigram-paigram-status.us-east.modal.run/";

    private static final String PREFS_NAME = "teamgram_server";
    private static final String KEY_HOST = "mtproto_host";
    private static final String KEY_PORT = "mtproto_port";

    private static final long REFRESH_INTERVAL_MS = 5 * 60 * 1000L;
    private static final long RETRY_INTERVAL_MS = 5 * 1000L;

    private static final Object lock = new Object();
    private static boolean started;
    private static boolean hasAddress;
    private static String mtprotoHost = "";
    private static int mtprotoPort;

    private TeamgramServerConfig() {
    }

    public static void init(Context context) {
        if (context == null) {
            return;
        }
        final Context appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        SharedPreferences preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        synchronized (lock) {
            if (!hasAddress) {
                String cachedHost = preferences.getString(KEY_HOST, "");
                int cachedPort = preferences.getInt(KEY_PORT, 0);
                if (!TextUtils.isEmpty(cachedHost) && cachedPort > 0) {
                    mtprotoHost = cachedHost;
                    mtprotoPort = cachedPort;
                    hasAddress = true;
                }
            }
        }
        applyToAccounts();
        boolean shouldStart;
        synchronized (lock) {
            shouldStart = !started;
            if (shouldStart) {
                started = true;
            }
        }
        if (shouldStart) {
            Thread thread = new Thread(() -> fetchLoop(appContext), "TeamgramServerConfig");
            thread.setDaemon(true);
            thread.start();
        }
    }

    public static boolean hasAddress() {
        synchronized (lock) {
            return hasAddress;
        }
    }

    private static void fetchLoop(Context context) {
        while (true) {
            boolean updated = fetchOnce(context);
            try {
                Thread.sleep(updated ? REFRESH_INTERVAL_MS : RETRY_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static boolean fetchOnce(Context context) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(STATUS_URL);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setInstanceFollowRedirects(true);

            int responseCode = connection.getResponseCode();
            if (responseCode < 200 || responseCode >= 300) {
                FileLog.e("Teamgram status HTTP " + responseCode);
                return false;
            }

            StringBuilder body = new StringBuilder();
            try (InputStream inputStream = connection.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line).append('\n');
                }
            }

            JSONObject json = new JSONObject(body.toString());
            String host = json.optString("mtproto_host", "");
            int port = json.optInt("mtproto_port", 0);
            if (TextUtils.isEmpty(host) || port <= 0) {
                String tcp = json.optString("mtproto_tcp", "");
                int separator = tcp.lastIndexOf(':');
                if (separator > 0 && separator + 1 < tcp.length()) {
                    host = tcp.substring(0, separator);
                    try {
                        port = Integer.parseInt(tcp.substring(separator + 1));
                    } catch (NumberFormatException ignore) {
                        port = 0;
                    }
                }
            }
            if (TextUtils.isEmpty(host) || port <= 0) {
                FileLog.e("Teamgram status response has no MTProto tunnel");
                return false;
            }

            String resolvedHost = resolveIpv4(host);
            if (TextUtils.isEmpty(resolvedHost)) {
                FileLog.e("Teamgram tunnel host cannot be resolved: " + host);
                return false;
            }

            boolean changed;
            synchronized (lock) {
                changed = !hasAddress || !resolvedHost.equals(mtprotoHost) || port != mtprotoPort;
                mtprotoHost = resolvedHost;
                mtprotoPort = port;
                hasAddress = true;
            }
            if (changed) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("Teamgram tunnel updated: " + host + " -> " + resolvedHost + ":" + port);
                }
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_HOST, resolvedHost)
                        .putInt(KEY_PORT, port)
                        .apply();
                applyToAccounts();
            }
            return true;
        } catch (Throwable e) {
            FileLog.e(e, false);
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String resolveIpv4(String host) {
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (address instanceof Inet4Address) {
                    return address.getHostAddress();
                }
            }
        } catch (Throwable e) {
            FileLog.e(e, false);
        }
        return "";
    }

    private static void applyToAccounts() {
        String host;
        int port;
        synchronized (lock) {
            if (!hasAddress) {
                return;
            }
            host = mtprotoHost;
            port = mtprotoPort;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                ConnectionsManager.getInstance(a).applyDatacenterAddress(1, host, port);
            } catch (Throwable e) {
                FileLog.e(e, false);
            }
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("Applied Teamgram DC1 address " + host + ":" + port);
        }
    }
}
