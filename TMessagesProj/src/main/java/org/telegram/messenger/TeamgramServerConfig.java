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
import java.util.ArrayList;

/**
 * Resolves the current Teamgram MTProto tunnel from the stable Modal status endpoint.
 *
 * The raw TCP tunnel exposed by Modal changes its host:port whenever the container
 * is recycled, so the app fetches it on demand when no cached address is available
 * and applies the result to datacenter 1 (the only datacenter used by Teamgram).
 */
public final class TeamgramServerConfig implements NotificationCenter.NotificationCenterDelegate {

    public static final String STATUS_URL = "https://aowneitg7388--paigram-paigram-status.us-east.modal.run/";

    public interface Callback {
        void onAddress(String host, int port);
        void onFailure();
    }

    private static final String PREFS_NAME = "teamgram_server";
    private static final String KEY_HOST = "mtproto_host";
    private static final String KEY_PORT = "mtproto_port";
    private static final String KEY_TIME = "mtproto_time";

    private static final long CACHE_TTL_MS = 30 * 1000L;
    private static final long CONNECT_STALL_REFRESH_DELAY_MS = 8 * 1000L;
    private static final long FORCED_REFRESH_COOLDOWN_MS = 30 * 1000L;
    private static final int MAX_FETCH_RESTARTS = 3;

    private static final Object lock = new Object();
    private static final Object prefsLock = new Object();
    private static final TeamgramServerConfig instance = new TeamgramServerConfig();
    private static final ArrayList<Callback> pendingCallbacks = new ArrayList<>();

    private static final Runnable stallRefreshRunnable = TeamgramServerConfig::refreshIfConnectionStalled;

    private static boolean observersRegistered;
    private static boolean fetching;
    private static int generation;
    private static long cacheVersion;
    private static boolean hasAddress;
    private static String mtprotoHost = "";
    private static int mtprotoPort;
    private static long cacheTime;
    private static Context appContext;
    private static boolean stallRefreshScheduled;
    private static long lastForcedRefreshTime;

    private TeamgramServerConfig() {
    }

    public static void init(Context context) {
        if (context == null) {
            return;
        }
        final Context appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        TeamgramServerConfig.appContext = appContext;
        SharedPreferences preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean registerObservers = false;
        synchronized (lock) {
            if (!hasAddress) {
                String cachedHost = preferences.getString(KEY_HOST, "");
                int cachedPort = preferences.getInt(KEY_PORT, 0);
                if (!TextUtils.isEmpty(cachedHost) && cachedPort > 0) {
                    mtprotoHost = cachedHost;
                    mtprotoPort = cachedPort;
                    cacheTime = preferences.getLong(KEY_TIME, 0L);
                    hasAddress = true;
                }
            }
            if (!observersRegistered) {
                observersRegistered = true;
                registerObservers = true;
            }
        }
        if (registerObservers) {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                NotificationCenter.getInstance(a).addObserver(instance, NotificationCenter.didUpdateConnectionState);
            }
        }
        applyToAccounts();
    }

    /**
     * Cache-first address lookup. Never blocks the calling thread; the callback is
     * always invoked on the UI thread exactly once.
     *
     * - Cache hit: callback receives the cached address immediately.
     * - Cache miss: a single background request is shared by concurrent callers.
     */
    public static void fetchDcAddress(final Callback callback) {
        if (callback == null) {
            return;
        }
        final String cachedHost;
        final int cachedPort;
        final Context context;
        final int fetchGeneration;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            // A tunnel address changes whenever the server container is recycled, so
            // keep the cached entry only for a short window. Stale entries still
            // serve as a fallback if the status endpoint cannot be reached.
            if (hasAddress && cacheTime > 0 && now - cacheTime < CACHE_TTL_MS) {
                cachedHost = mtprotoHost;
                cachedPort = mtprotoPort;
                context = null;
                fetchGeneration = 0;
            } else {
                cachedHost = null;
                cachedPort = 0;
                context = appContext;
                fetchGeneration = generation;
                if (context != null) {
                    pendingCallbacks.add(callback);
                    if (fetching) {
                        return;
                    }
                    fetching = true;
                }
            }
        }
        if (cachedHost != null) {
            AndroidUtilities.runOnUIThread(() -> callback.onAddress(cachedHost, cachedPort));
            return;
        }
        if (context == null) {
            AndroidUtilities.runOnUIThread(callback::onFailure);
            return;
        }
        startFetch(context, fetchGeneration, 0);
    }

    /**
     * Removes a callback that has not been invoked yet, for example when the
     * requesting UI is destroyed while an address lookup is still in flight.
     */
    public static void cancelFetchCallback(Callback callback) {
        if (callback == null) {
            return;
        }
        synchronized (lock) {
            pendingCallbacks.remove(callback);
        }
    }

    /**
     * Invalidates the cached address that failed to connect. If failedHost is null
     * or empty, the current cache is cleared unconditionally. If a different address
     * is already cached (for example a concurrent refresh succeeded), the cache is
     * kept.
     */
    public static void invalidateDcAddress(String failedHost, int failedPort) {
        final Context context;
        final long removeVersion;
        synchronized (lock) {
            if (!hasAddress) {
                return;
            }
            if (!TextUtils.isEmpty(failedHost) && (!failedHost.equals(mtprotoHost) || failedPort != mtprotoPort)) {
                return;
            }
            hasAddress = false;
            mtprotoHost = "";
            mtprotoPort = 0;
            cacheTime = 0;
            generation++;
            cacheVersion++;
            removeVersion = cacheVersion;
            context = appContext;
        }
        if (context != null) {
            removeFromPreferences(context, removeVersion);
        }
    }

    private static void refreshDcAddress() {
        final Context context;
        final int fetchGeneration;
        synchronized (lock) {
            context = appContext;
            if (context == null || fetching) {
                return;
            }
            fetching = true;
            fetchGeneration = generation;
        }
        startFetch(context, fetchGeneration, 0);
    }

    private static void scheduleStallRefresh() {
        synchronized (lock) {
            if (stallRefreshScheduled) {
                return;
            }
            stallRefreshScheduled = true;
        }
        AndroidUtilities.runOnUIThread(stallRefreshRunnable, CONNECT_STALL_REFRESH_DELAY_MS);
    }

    private static void cancelStallRefresh() {
        boolean cancel;
        synchronized (lock) {
            cancel = stallRefreshScheduled;
            stallRefreshScheduled = false;
        }
        if (cancel) {
            AndroidUtilities.cancelRunOnUIThread(stallRefreshRunnable);
        }
    }

    private static void refreshIfConnectionStalled() {
        synchronized (lock) {
            stallRefreshScheduled = false;
        }
        if (appContext == null || !ApplicationLoader.isNetworkOnline()) {
            return;
        }
        boolean stalled = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                int state = ConnectionsManager.getInstance(a).getConnectionState();
                if (state == ConnectionsManager.ConnectionStateConnecting || state == ConnectionsManager.ConnectionStateConnectingToProxy) {
                    stalled = true;
                    break;
                }
            } catch (Throwable e) {
                FileLog.e(e, false);
            }
        }
        if (!stalled) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (now - lastForcedRefreshTime < FORCED_REFRESH_COOLDOWN_MS) {
                return;
            }
            lastForcedRefreshTime = now;
        }
        refreshDcAddress();
    }

    private static void startFetch(final Context context, final int fetchGeneration, final int restarts) {
        Thread thread = new Thread(() -> {
            Address address = fetchOnce();
            String resolvedHost = null;
            int resolvedPort = 0;
            if (address != null) {
                resolvedHost = resolveIpv4(address.host);
                if (!TextUtils.isEmpty(resolvedHost)) {
                    resolvedPort = address.port;
                } else {
                    resolvedHost = null;
                }
            }

            ArrayList<Callback> callbacks = null;
            boolean failed = false;
            boolean restart = false;
            int nextGeneration = 0;
            long saveVersion = -1;
            String saveHost = null;
            int savePort = 0;
            long saveTime = 0;
            synchronized (lock) {
                if (resolvedHost != null && fetchGeneration == generation) {
                    mtprotoHost = resolvedHost;
                    mtprotoPort = resolvedPort;
                    hasAddress = true;
                    cacheTime = System.currentTimeMillis();
                    cacheVersion++;
                    saveVersion = cacheVersion;
                    saveHost = resolvedHost;
                    savePort = resolvedPort;
                    saveTime = cacheTime;
                    callbacks = new ArrayList<>(pendingCallbacks);
                    pendingCallbacks.clear();
                    fetching = false;
                } else if (fetchGeneration != generation && restarts < MAX_FETCH_RESTARTS) {
                    // Cache was invalidated while the request was in flight; discard the
                    // stale result and fetch again for the waiting callers.
                    restart = true;
                    nextGeneration = generation;
                } else {
                    callbacks = new ArrayList<>(pendingCallbacks);
                    pendingCallbacks.clear();
                    fetching = false;
                    if (hasAddress && !TextUtils.isEmpty(mtprotoHost) && mtprotoPort > 0) {
                        resolvedHost = mtprotoHost;
                        resolvedPort = mtprotoPort;
                    } else {
                        failed = true;
                    }
                }
            }

            if (restart) {
                startFetch(context, nextGeneration, restarts + 1);
                return;
            }

            if (saveVersion >= 0) {
                saveToPreferences(context, saveHost, savePort, saveTime, saveVersion);
            }

            if (resolvedHost != null && !failed) {
                applyToAccounts();
            }

            if (callbacks != null) {
                final ArrayList<Callback> result = callbacks;
                if (failed) {
                    AndroidUtilities.runOnUIThread(() -> {
                        for (Callback callback : result) {
                            callback.onFailure();
                        }
                    });
                } else {
                    final String host = resolvedHost;
                    final int port = resolvedPort;
                    AndroidUtilities.runOnUIThread(() -> {
                        for (Callback callback : result) {
                            callback.onAddress(host, port);
                        }
                    });
                }
            }
        }, "TeamgramServerConfigFetch");
        thread.setDaemon(true);
        thread.start();
    }

    private static void saveToPreferences(Context context, String host, int port, long time, long expectedVersion) {
        synchronized (prefsLock) {
            synchronized (lock) {
                if (cacheVersion != expectedVersion || !hasAddress
                        || !host.equals(mtprotoHost) || port != mtprotoPort) {
                    return;
                }
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_HOST, host)
                    .putInt(KEY_PORT, port)
                    .putLong(KEY_TIME, time)
                    .apply();
        }
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("Teamgram tunnel cached: " + host + ":" + port);
        }
    }

    private static void removeFromPreferences(Context context, long expectedVersion) {
        synchronized (prefsLock) {
            synchronized (lock) {
                if (cacheVersion != expectedVersion || hasAddress) {
                    return;
                }
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_HOST)
                    .remove(KEY_PORT)
                    .remove(KEY_TIME)
                    .apply();
        }
    }

    private static final class Address {
        final String host;
        final int port;

        Address(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    private static Address fetchOnce() {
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
                return null;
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
                return null;
            }
            return new Address(host, port);
        } catch (Throwable e) {
            FileLog.e(e, false);
            return null;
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

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id != NotificationCenter.didUpdateConnectionState) {
            return;
        }
        int state = ConnectionsManager.getInstance(account).getConnectionState();
        if (state == ConnectionsManager.ConnectionStateWaitingForNetwork) {
            // No network is not evidence that the cached tunnel address is stale.
            return;
        }
        if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
            cancelStallRefresh();
            return;
        }
        if ((state == ConnectionsManager.ConnectionStateConnecting || state == ConnectionsManager.ConnectionStateConnectingToProxy)
                && ApplicationLoader.isNetworkOnline()) {
            scheduleStallRefresh();
        }
    }
}
