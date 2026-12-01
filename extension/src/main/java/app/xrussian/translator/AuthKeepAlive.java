package app.xrussian.translator;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Keeps only a user-initiated OAuth operation foreground while its browser is visible. */
public final class AuthKeepAlive extends Service {
    private static final String CHANNEL = "xrt_chatgpt_login";
    private static final String EXTRA_LEASE = "app.xrussian.translator.auth.lease";
    private static final int NOTIFICATION_ID = 0x58525441;
    private static final int MAX_TIMEOUT_MS = 300000;
    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, Ticket> tickets = new LinkedHashMap<>();
    private static AuthKeepAlive running;
    private boolean promoted;

    private static final class Ticket {
        final String token = UUID.randomUUID().toString();
        final int timeoutMs;
        final CompletableFuture<Void> ready = new CompletableFuture<>();
        AuthKeepAlive owner;
        Runnable expiry;
        boolean closed;
        Ticket(int timeoutMs) { this.timeoutMs = timeoutMs; }
    }

    /** No Activity or credential is retained by a lease. Closing it is idempotent. */
    public static final class Lease implements AutoCloseable {
        private final Ticket ticket;
        private Lease(Ticket ticket) { this.ticket = ticket; }
        @Override public void close() { release(ticket); }
    }

    /** Must run on a worker before opening Chrome. Returning means startForeground succeeded. */
    public static Lease begin(Activity activity, int timeoutMs) throws TranslationException {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
            || timeoutMs <= 0 || timeoutMs > MAX_TIMEOUT_MS || Looper.myLooper() == Looper.getMainLooper())
            throw unavailable();
        final Context context = activity.getApplicationContext();
        if (context == null) throw unavailable();
        final Ticket ticket = new Ticket(timeoutMs);
        synchronized (LOCK) {
            if (tickets.size() >= 4) throw unavailable();
            tickets.put(ticket.token, ticket);
        }
        // All start/stop IPC is serialized on the main loop, without waiting on that loop.
        // In particular, a late start cannot revive a lease which already timed out.
        if (!MAIN.post(() -> start(context, ticket))) {
            release(ticket);
            throw unavailable();
        }
        try {
            ticket.ready.get(8, TimeUnit.SECONDS);
            synchronized (LOCK) {
                if (ticket.closed || tickets.get(ticket.token) != ticket || ticket.owner == null) throw unavailable();
            }
            return new Lease(ticket);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            release(ticket);
            throw unavailable();
        } catch (Exception failure) {
            release(ticket);
            throw unavailable();
        }
    }

    private static void start(Context context, Ticket ticket) {
        synchronized (LOCK) { if (ticket.closed || tickets.get(ticket.token) != ticket) return; }
        try {
            Intent intent = new Intent(context, AuthKeepAlive.class).putExtra(EXTRA_LEASE, ticket.token);
            if (context.startForegroundService(intent) == null) release(ticket);
        } catch (RuntimeException | LinkageError unavailable) { release(ticket); }
    }

    private static TranslationException unavailable() {
        return new TranslationException("Не удалось поддержать вход в фоне. Откройте X → Русский и начните вход заново.",
            "SERVICE_UNAVAILABLE", 0, 0);
    }

    @Override public void onCreate() {
        super.onCreate();
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) throw new IllegalStateException();
            NotificationChannel channel = new NotificationChannel(CHANNEL, "Вход в ChatGPT", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
            Notification.Builder notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("Вход в ChatGPT")
                .setContentText("Завершите вход в браузере, затем вернитесь в X → Русский.")
                .setCategory(Notification.CATEGORY_SERVICE).setOnlyAlertOnce(true).setOngoing(true);
            Intent launch = new Intent(this, LauncherActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            notification.setContentIntent(PendingIntent.getActivity(this, NOTIFICATION_ID, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            // All APIs in this method exist at the extension's API-29 floor. No permission prompt.
            startForeground(NOTIFICATION_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            promoted = true;
        } catch (RuntimeException | LinkageError failure) { promoted = false; }
        synchronized (LOCK) { running = this; }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String token = intent == null ? null : intent.getStringExtra(EXTRA_LEASE);
        Ticket ticket;
        synchronized (LOCK) { ticket = tickets.get(token); }
        if (ticket != null) {
            if (!promoted) release(ticket);
            else synchronized (LOCK) {
                if (!ticket.closed && tickets.get(ticket.token) == ticket) {
                    ticket.owner = this;
                    if (ticket.expiry == null) {
                        ticket.expiry = () -> release(ticket);
                        if (!MAIN.postDelayed(ticket.expiry, ticket.timeoutMs)) {
                            release(ticket);
                            stopIfUnused();
                            return START_NOT_STICKY;
                        }
                    }
                    ticket.ready.complete(null);
                }
            }
        }
        stopIfUnused();
        return START_NOT_STICKY;
    }

    private static void release(Ticket ticket) {
        AuthKeepAlive service;
        synchronized (LOCK) {
            if (ticket.closed) return;
            ticket.closed = true;
            tickets.remove(ticket.token);
            if (ticket.expiry != null) MAIN.removeCallbacks(ticket.expiry);
            ticket.ready.completeExceptionally(unavailable());
            service = running;
        }
        if (service != null) MAIN.post(service::stopIfUnused);
    }

    private void stopIfUnused() {
        synchronized (LOCK) { if (running != this || !tickets.isEmpty()) return; }
        // start(context,ticket) also runs on MAIN, so no new start can overtake this stop IPC.
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        ArrayList<Ticket> owned = new ArrayList<>();
        synchronized (LOCK) {
            if (running == this) running = null;
            for (Ticket ticket : tickets.values()) if (ticket.owner == this) owned.add(ticket);
        }
        // A new lease awaiting its next service instance must survive the previous instance's destroy.
        for (Ticket ticket : owned) release(ticket);
        super.onDestroy();
    }

    // Android 15+ calls this when the shared dataSync budget is exhausted. Declaring a
    // callback is safe on API 29; never invoke the newer superclass method there.
    public void onTimeout(int startId, int foregroundServiceType) {
        ArrayList<Ticket> owned = new ArrayList<>();
        synchronized (LOCK) {
            for (Ticket ticket : tickets.values()) if (ticket.owner == this) owned.add(ticket);
        }
        for (Ticket ticket : owned) release(ticket);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
