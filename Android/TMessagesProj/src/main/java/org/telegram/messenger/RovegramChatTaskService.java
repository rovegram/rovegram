package org.telegram.messenger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import androidx.core.app.NotificationCompat;

import org.telegram.ui.LaunchActivity;

/** User-started foreground work, separate from media saving and its notification/status registry. */
public class RovegramChatTaskService extends Service implements NotificationCenter.NotificationCenterDelegate {
    private static final String CHANNEL = (org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + "_chat_tasks");
    private static final int ID = 18021;
    private static RovegramChatTaskService instance;
    private RovegramChatJob ownedJob;

    public static boolean start() {
        try {
            Intent intent = new Intent(ApplicationLoader.applicationContext, RovegramChatTaskService.class);
            if (Build.VERSION.SDK_INT >= 26)
                ApplicationLoader.applicationContext.startForegroundService(intent);
            else
                ApplicationLoader.applicationContext.startService(intent);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    public static void refresh() {
        if (instance != null)
            instance.update();
    }

    private NotificationManager manager() {
        return (NotificationManager)getSystemService(NOTIFICATION_SERVICE);
    }

    private Notification notification(RovegramChatJob job) {
        Intent open = new Intent(this, LaunchActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.setAction(("org.telegram." + org.telegram.messenger.BuildConfig.ROVEGRAM_DATA_PREFIX + ".CHAT_TASK"));
        open.putExtra("currentAccount", job.account);
        NotificationCompat.Builder n =
                new NotificationCompat.Builder(this, CHANNEL)
                        .setSmallIcon(R.drawable.notification)
                        .setContentTitle(job.title)
                        .setContentText(job.status())
                        .setOnlyAlertOnce(true)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setContentIntent(PendingIntent.getActivity(
                                this, ID, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        if (RovegramChatJobPolicy.running(job.state)) {
            boolean scanning =
                    job.state == RovegramChatJobPolicy.State.SCANNING || job.state == RovegramChatJobPolicy.State.EXPORTING;
            n.setOngoing(true).setProgress(Math.max(1, job.total), job.done, scanning);
            Intent cancel =
                    new Intent(this, RovegramChatTaskService.class).setAction("cancel").putExtra("token", job.token);
            n.addAction(R.drawable.msg_close, LocaleController.getString(R.string.Cancel),
                        PendingIntent.getService(this, ID, cancel,
                                                 PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        } else
            n.setAutoCancel(true);
        return n.build();
    }

    private void update() {
        RovegramChatJob job = RovegramChatJob.active();
        if (job == null) {
            stopForeground(true);
            stopSelf();
            return;
        }
        try {
            if (RovegramChatJobPolicy.running(job.state))
                manager().notify(ID, notification(job));
            else {
                stopForeground(true);
                manager().notify(ID + 1, notification(job));
                stopSelf();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, LocaleController.getString(R.string.RovegramChatTasks), NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            manager().createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        RovegramChatJob job = RovegramChatJob.active();
        if (job == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ownedJob != null)
            NotificationCenter.getInstance(ownedJob.account).removeObserver(this, NotificationCenter.appDidLogout);
        ownedJob = job;
        NotificationCenter.getInstance(job.account).addObserver(this, NotificationCenter.appDidLogout);
        manager().cancel(ID + 1);
        startForeground(ID, notification(job));
        if (intent != null && "cancel".equals(intent.getAction()) && intent.getLongExtra("token", -1) == job.token)
            job.cancel();
        else
            job.start();
        update();
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int type) {
        RovegramChatJob job = RovegramChatJob.active();
        if (job != null)
            job.pause(LocaleController.getString(R.string.RovegramJobInterrupted));
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (instance == this)
            instance = null;
        // A stopping service must never pause a newer job admitted during its teardown.
        RovegramChatJob job = ownedJob;
        if (job != null)
            NotificationCenter.getInstance(job.account).removeObserver(this, NotificationCenter.appDidLogout);
        if (job != null && RovegramChatJobPolicy.running(job.state))
            job.pause(LocaleController.getString(R.string.RovegramJobInterrupted));
        ownedJob = null;
        super.onDestroy();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        RovegramChatJob job = RovegramChatJob.active();
        if (id == NotificationCenter.appDidLogout && job != null && job.account == account)
            job.cancel();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
