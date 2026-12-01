package local.tiertoggle;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.muntashirakon.adb.android.AdbMdns;

/**
 * Runs while the user is in Settings getting a pairing code. The pairing box in Settings
 * closes as soon as Settings is left, so the code is typed into this service's notification
 * (or into the app in split screen) instead of into the app's normal screen.
 */
public class PairingService extends Service {

    static final String ACTION_START = "local.tiertoggle.PAIR_START";
    static final String ACTION_CODE = "local.tiertoggle.PAIR_CODE";
    static final String ACTION_STOP = "local.tiertoggle.PAIR_STOP";
    static final String EXTRA_CODE = "code";

    private static final String CHANNEL = "pairing";
    private static final String REPLY_KEY = "pairing_code";
    private static final int NOTE_ID = 1;   // the one notification: pairing steps, then the result

    // Read by the app's screen. Written on the main thread only.
    static volatile boolean running;
    static volatile int pairingPort = -1;   // above 0 while the pairing box is open in Settings
    static volatile boolean working;        // a code is being checked
    static volatile String message = "";    // result of the last attempt
    static volatile Runnable onChange;      // set by the screen while it is visible

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AdbMdns search;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, PairingService.class).setAction(ACTION_START));
    }

    static void stop(Context c) {
        if (running) c.startService(new Intent(c, PairingService.class).setAction(ACTION_STOP));
    }

    static void submit(Context c, String code) {
        if (running) c.startService(new Intent(c, PairingService.class).setAction(ACTION_CODE).putExtra(EXTRA_CODE, code));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) {
            begin();
        } else if (ACTION_CODE.equals(action) && running) {
            String code = intent.getStringExtra(EXTRA_CODE);
            Bundle reply = RemoteInput.getResultsFromIntent(intent);
            if (code == null && reply != null && reply.getCharSequence(REPLY_KEY) != null) {
                code = reply.getCharSequence(REPLY_KEY).toString();
            }
            tryCode(code == null ? "" : code.replaceAll("[^0-9]", ""));
        } else {
            finish(null);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopSearch();
        worker.shutdownNow();
        running = false;
        working = false;
        pairingPort = -1;
        changed();
        super.onDestroy();
    }

    // ------------------------------------------------------------ steps

    private void begin() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Pairing", NotificationManager.IMPORTANCE_HIGH);
        channel.setSound(null, null);
        channel.enableVibration(false);
        nm.createNotificationChannel(channel);

        running = true;
        working = false;
        pairingPort = -1;
        message = "";
        startForeground(NOTE_ID, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);

        stopSearch();
        search = new AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING, (host, port) -> main.post(() -> {
            if (!running) return;
            int next = host != null && port > 0 ? port : -1;
            if (next == pairingPort) return;
            pairingPort = next;
            update();
        }));
        search.start();
        changed();
    }

    private void tryCode(String code) {
        if (working) return;
        int port = pairingPort;
        if (port <= 0) {
            message = "The pairing box is not open. In Settings tap \"Pair device with pairing code\" first.";
            update();
            return;
        }
        if (code.length() != 6) {
            message = "The code has 6 digits. Try again.";
            update();
            return;
        }
        working = true;
        message = "";
        update();
        worker.execute(() -> {
            String problem = null;
            try {
                AdbLink.get(this).pairWith(port, code);
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                problem = cause.getClass().getSimpleName();
            }
            String failed = problem;
            main.post(() -> {
                working = false;
                if (failed == null) {
                    finish("Paired. Tap to go back to Tier Toggle.");
                } else {
                    message = "That code was not accepted. Check the 6 digits and try again. (" + failed + ")";
                    update();
                }
            });
        });
    }

    /** Ends the service. A text stays behind as a normal notification that opens the app. */
    private void finish(String doneText) {
        stopSearch();
        running = false;
        working = false;
        pairingPort = -1;
        if (doneText == null) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            // One notification only: the pairing notification itself turns into the result.
            // Removing it right after the user typed the code into it makes the system keep
            // the old one on screen beside a new one (reported by the user, 2026-12-01).
            message = "";
            stopForeground(STOP_FOREGROUND_DETACH);
            Notification.Builder b = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(Icon.createWithResource(this, R.drawable.ic_note))
                    .setContentTitle("Tier Toggle")
                    .setContentText(doneText)
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setContentIntent(openApp());
            getSystemService(NotificationManager.class).notify(NOTE_ID, b.build());
        }
        changed();
        stopSelf();
    }

    private void stopSearch() {
        if (search != null) {
            try {
                search.stop();
            } catch (Throwable ignored) {
            }
            search = null;
        }
    }

    private void update() {
        if (running) getSystemService(NotificationManager.class).notify(NOTE_ID, note());
        changed();
    }

    private static void changed() {
        Runnable r = onChange;
        if (r != null) r.run();
    }

    // ------------------------------------------------------------ notification

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification note() {
        String title, text;
        if (working) {
            title = "Pairing…";
            text = "Checking the code.";
        } else if (pairingPort > 0) {
            title = "Enter the pairing code";
            text = "Tap \"Enter code\" and type the 6 digits shown in Settings.";
        } else {
            title = "Waiting for the pairing code";
            text = "In Settings open Wireless debugging and tap \"Pair device with pairing code\".";
        }
        if (!message.isEmpty()) text = message;

        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(Icon.createWithResource(this, R.drawable.ic_note))
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(false)
                .setContentIntent(openApp());

        if (pairingPort > 0 && !working) {
            PendingIntent send = PendingIntent.getService(this, 1,
                    new Intent(this, PairingService.class).setAction(ACTION_CODE),
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            RemoteInput input = new RemoteInput.Builder(REPLY_KEY).setLabel("6-digit code").build();
            b.addAction(new Notification.Action.Builder(null, "Enter code", send).addRemoteInput(input).build());
        }
        PendingIntent cancel = PendingIntent.getService(this, 2,
                new Intent(this, PairingService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        b.addAction(new Notification.Action.Builder(null, "Cancel", cancel).build());
        return b.build();
    }
}
