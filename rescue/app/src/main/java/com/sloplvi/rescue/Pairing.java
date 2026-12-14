package com.sloplvi.rescue;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import io.github.muntashirakon.adb.android.AdbMdns;

/**
 * Pairing without leaving Settings: the code is typed into a notification, so the
 * "Pair device with pairing code" box stays open. The pairing port is found automatically.
 */
public final class Pairing {
    static final String CHANNEL = "pair";
    static final int ID = 1;
    static final String KEY_CODE = "code";
    static final String ACTION_CODE = "com.sloplvi.rescue.PAIR_CODE";

    static volatile int pairPort = -1;
    static volatile String status = "";
    private static AdbMdns mdns;
    static Runnable onChange;

    static void start(Context ctx) {
        Context app = ctx.getApplicationContext();
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Pairing", NotificationManager.IMPORTANCE_HIGH));
        pairPort = -1;
        if (mdns != null) mdns.stop();
        mdns = new AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING, (host, port) -> {
            if (port > 0) {
                pairPort = port;
                show(app, "Pairing box found. Tap “Enter code” and type the 6-digit code.", true);
            }
        });
        mdns.start();
        show(app, "Now open Wireless debugging → Pair device with pairing code. Then tap “Enter code” here.", true);
    }

    static void stop() {
        if (mdns != null) { mdns.stop(); mdns = null; }
    }

    static void show(Context app, String text, boolean askCode) {
        status = text;
        Notification.Builder b = new Notification.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("BleedSeed Rescue")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(true)
                .setOngoing(askCode)
                .setContentIntent(PendingIntent.getActivity(app, 0, new Intent(app, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        if (askCode) {
            RemoteInput input = new RemoteInput.Builder(KEY_CODE)
                    .setLabel(pairPort > 0 ? "6-digit code" : "Code, or: port code").build();
            PendingIntent pi = PendingIntent.getBroadcast(app, 1,
                    new Intent(ACTION_CODE).setPackage(app.getPackageName()),
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(null, "Enter code", pi).addRemoteInput(input).build());
        }
        app.getSystemService(NotificationManager.class).notify(ID, b.build());
        Runnable r = onChange;
        if (r != null) new Handler(Looper.getMainLooper()).post(r);
    }

    /** Receives the code typed into the notification. */
    public static final class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            Bundle in = RemoteInput.getResultsFromIntent(intent);
            CharSequence typed = in == null ? null : in.getCharSequence(KEY_CODE);
            Context app = ctx.getApplicationContext();
            if (typed == null) return;
            String[] parts = typed.toString().trim().split("[\\s:]+");
            int port = pairPort;
            String code = parts[parts.length - 1];
            if (parts.length >= 2) {
                try { port = Integer.parseInt(parts[0]); } catch (NumberFormatException ignored) { }
            }
            if (port <= 0) {
                show(app, "Couldn't find the pairing box. Type the port from it and the code, like: 37123 123456", true);
                return;
            }
            final int p = port;
            show(app, "Pairing…", false);
            PendingResult pr = goAsync();
            new Thread(() -> {
                try {
                    boolean ok = Adb.get(app).pair("127.0.0.1", p, code);
                    if (ok) { stop(); show(app, "Paired. Go back to BleedSeed Rescue.", false); }
                    else show(app, "Pairing didn't work. Check the code and try again.", true);
                } catch (Throwable t) {
                    show(app, "Pairing failed: " + t.getMessage() + ". Get a new code and try again.", true);
                } finally {
                    pr.finish();
                }
            }).start();
        }
    }
}
