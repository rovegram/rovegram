package org.telegram.messenger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import androidx.core.app.NotificationCompat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import org.telegram.ui.Components.RovegramSettingsFeedback;
import org.telegram.ui.LaunchActivity;

/** Owns ongoing save work independently of the fragment that selected the media. Main-thread state. */
public class RovegramBatchSaveService extends Service {
    private static final String CHANNEL = (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_batch_save");
    private static final int ONGOING_ID = 18011, RESULT_ID = 18012;
    private static final LinkedHashMap<Integer, Job> jobs = new LinkedHashMap<>();
    private static int nextId = 1;
    private static RovegramBatchSaveService instance;
    private static final ArrayList<Runnable> retryTasks = new ArrayList<>();
    private static int resultSaved, resultFailed;
    private long lastUpdate;
    private int latestStartId;

    private static class Job {
        Runnable start, cancel;
        int total, done;
        int account;
        long accountOwner;
        boolean started;
        RovegramBatchSaveService owner;
    }

    public static int enqueue(int total, Runnable start, Runnable cancel) {
        return enqueue(-1, total, start, cancel);
    }

    public static int enqueue(int account, int total, Runnable start, Runnable cancel) {
        if (jobs.isEmpty() && retryTasks.isEmpty()) {
            resultSaved = 0;
            resultFailed = 0;
        }
        int id = nextId++;
        Job job = new Job();
        job.account = account;
        job.accountOwner = account >= 0 ? UserConfig.getInstance(account).getClientUserId() : 0;
        job.total = total;
        job.start = start;
        job.cancel = cancel;
        jobs.put(id, job);
        try {
            Intent intent = new Intent(ApplicationLoader.applicationContext, RovegramBatchSaveService.class);
            if (Build.VERSION.SDK_INT >= 26)
                ApplicationLoader.applicationContext.startForegroundService(intent);
            else
                ApplicationLoader.applicationContext.startService(intent);
            android.widget.Toast
                    .makeText(ApplicationLoader.applicationContext,
                              LocaleController.formatString(R.string.RovegramBatchSaveStarted, total),
                              android.widget.Toast.LENGTH_SHORT)
                    .show();
            RovegramBatchSaveStatus.add(id, account, total, cancel);
            return id;
        } catch (Exception e) {
            jobs.remove(id);
            FileLog.e(e);
            android.widget.Toast
                    .makeText(ApplicationLoader.applicationContext,
                              LocaleController.getString(R.string.RovegramBatchSaveStartFailed),
                              android.widget.Toast.LENGTH_LONG)
                    .show();
            return 0;
        }
    }

    public static void progress(int id, int done) {
        AndroidUtilities.runOnUIThread(() -> {
            Job job = jobs.get(id);
            if (job == null)
                return;
            job.done = Math.max(job.done, Math.min(done, job.total));
            RovegramBatchSaveStatus.progress(id, job.done);
            if (instance != null && SystemClock.elapsedRealtime() - instance.lastUpdate >= 750)
                instance.refresh();
        });
    }

    public static void finish(int id, int saved, int failed, boolean cancelled, Runnable retry) {
        Job job = jobs.remove(id);
        if (job == null)
            return;
        RovegramBatchSaveStatus.remove(id);
        if (!cancelled && saved + failed > 0)
            RovegramSettingsFeedback.showSaveResult(job.account, job.accountOwner, saved, failed);
        resultSaved += saved;
        resultFailed += failed;
        if (!cancelled && retry != null)
            retryTasks.add(retry);
        if (instance == null)
            return;
        String message = LocaleController.formatString(R.string.RovegramBatchSaveResult, resultSaved, resultFailed);
        if (cancelled)
            message = LocaleController.getString(R.string.RovegramBatchSaveCancelled) + " · " + message;
        NotificationCompat.Builder result =
                instance.builder()
                        .setContentTitle(LocaleController.getString(R.string.RovegramBatchSaveTitle))
                        .setContentText(message)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(message))
                        .setAutoCancel(true);
        if (!retryTasks.isEmpty())
            result.addAction(R.drawable.msg_retry, LocaleController.getString(R.string.Retry),
                             instance.action("retry"));
        try {
            instance.manager().notify(CHANNEL, RESULT_ID, result.build());
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (jobs.isEmpty()) {
            instance.stopForeground(true);
            instance.stopSelf(instance.latestStartId);
        } else
            instance.refresh();
    }

    private NotificationManager manager() {
        return (NotificationManager)getSystemService(NOTIFICATION_SERVICE);
    }

    private PendingIntent action(String action) {
        Intent intent = new Intent(this, RovegramBatchSaveService.class).setAction(action);
        int request = action.equals("cancel") ? 1 : 2;
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= 26)
            return PendingIntent.getForegroundService(this, request, intent, flags);
        return PendingIntent.getService(this, request, intent, flags);
    }

    private NotificationCompat.Builder builder() {
        Intent open = new Intent(this, LaunchActivity.class)
                              .setAction(("org.telegram." + org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + ".BATCH_SAVE"))
                              .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentIntent(PendingIntent.getActivity(
                        this, 18011, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW);
    }

    private Notification ongoing() {
        int total = 0, done = 0;
        for (Job job : jobs.values()) {
            total += job.total;
            done += job.done;
        }
        return builder()
                .setContentTitle(LocaleController.getString(R.string.RovegramBatchSaveTitle))
                .setContentText(LocaleController.formatString(R.string.RovegramBatchSaveProgress, done, total))
                .setProgress(Math.max(1, total), done, false)
                .setOngoing(true)
                .addAction(R.drawable.msg_close, LocaleController.getString(R.string.Cancel), action("cancel"))
                .build();
    }

    private void refresh() {
        lastUpdate = SystemClock.elapsedRealtime();
        manager().notify(ONGOING_ID, ongoing());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel =
                    new NotificationChannel(CHANNEL, LocaleController.getString(R.string.RovegramBatchSaveTitle),
                                            NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            manager().createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        startForeground(ONGOING_ID, ongoing());
        if (intent != null && "cancel".equals(intent.getAction())) {
            for (Job job : new ArrayList<>(jobs.values()))
                job.cancel.run();
        } else if (intent != null && "retry".equals(intent.getAction())) {
            ArrayList<Runnable> retries = new ArrayList<>(retryTasks);
            retryTasks.clear();
            resultSaved = 0;
            resultFailed = 0;
            manager().cancel(CHANNEL, RESULT_ID);
            if (retries.isEmpty())
                android.widget.Toast
                        .makeText(this, LocaleController.getString(R.string.RovegramBatchSaveExpired),
                                  android.widget.Toast.LENGTH_LONG)
                        .show();
            for (Runnable retry : retries)
                retry.run();
        }
        for (Job job : new ArrayList<>(jobs.values()))
            if (!job.started) {
                job.started = true;
                job.owner = this;
                job.start.run();
            }
        if (jobs.isEmpty()) {
            stopForeground(true);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        for (Job job : new ArrayList<>(jobs.values()))
            job.cancel.run();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        for (Job job : new ArrayList<>(jobs.values()))
            if (job.owner == this)
                job.cancel.run();
        for (java.util.Map.Entry<Integer, Job> entry : new ArrayList<>(jobs.entrySet())) {
            if (entry.getValue().owner == this) {
                jobs.remove(entry.getKey());
                RovegramBatchSaveStatus.remove(entry.getKey());
            }
        }
        if (instance == this)
            instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
