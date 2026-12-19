/*
Copyright (C) Max Kastanas 2012

 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 *
 */
package com.max2idea.android.limbo.machine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiManager.WifiLock;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.PowerManager.WakeLock;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.limbo.emu.lib.R;
import com.max2idea.android.limbo.files.FileUtils;
import com.max2idea.android.limbo.main.Config;
import com.max2idea.android.limbo.main.LimboActivity;
import com.max2idea.android.limbo.main.LimboSettingsManager;
import com.max2idea.android.limbo.network.NetworkUtils;
import com.max2idea.android.limbo.toast.ToastUtils;
import com.max2idea.android.limbo.vm.VmInstance;
import com.max2idea.android.limbo.vm.VmManager;

/** MachineService is responsible only for owning and starting the thread that executes the jni part
 * This implementation is needed for Android to make sure that the process is started from a
 * foreground service so it will remain alive but with its thread running in the background.
 * All other communications with the native process will happen via MachineController -> MachineExecutor.
  */
public class MachineService extends Service {
    public static final int notifID = 1000;
    public static final String EXTRA_VM_ID = "vm_id";
    private static final String TAG = "MachineService";
    private static MachineService service;
    public Thread limboThread;
    private NotificationCompat.Builder builder;
    private Notification mNotification;
    private WifiLock mWifiLock;
    private WakeLock mWakeLock;
    private String activeVmId;
    private int activeNotifId = notifID;

    public static MachineService getService() {
        return service;
    }
    @Override
    public void onCreate() {
        Log.d(TAG, "Creating Service");
        service = this;
    }

    @Override
    public IBinder onBind(Intent arg0) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) {
            return START_NOT_STICKY;
        }
        final String action = intent.getAction();
        final Bundle b = intent.getExtras();

        if (limboThread != null)
            return START_NOT_STICKY;

        if (action.equals(Config.ACTION_START)) {
            if (MachineController.getInstance().getMachine() == null)
                return START_NOT_STICKY;

            activeVmId = (b != null) ? b.getString(EXTRA_VM_ID, null) : null;
            if (activeVmId != null) {
                VmInstance instance = VmManager.getInstance(this).getInstanceById(activeVmId);
                activeNotifId = (instance != null) ? instance.getNotificationId() : notifID;
            } else {
                activeNotifId = notifID;
            }

            String text = MachineController.getInstance().getMachine().getName() + ": VM Running";
            if (MachineController.getInstance().isVNCEnabled()) {
                text += " - " + service.getString(R.string.vncServer);
                text += ": " + NetworkUtils.getVNCAddress(service) + ":" + Config.defaultVNCPort;
            }
            // we need to start the service in the foreground
            setUpAsForeground(text);

            // start logging
            FileUtils.startLogging();

            // start the thread in the background
            ThreadGroup group = new ThreadGroup("threadGroup");
            //FIXME: For now we set an abnormally very high stack size to overcome an issue with the
            // SDL audio failing with StackOverflowError when resuming the vm.
            limboThread = new Thread(group, new Runnable() {
                public void run() {
                    startVM();
                }
            }, "LimboThread", Config.stackSize);
            if (LimboSettingsManager.getPrio(this))
                limboThread.setPriority(Thread.MAX_PRIORITY);
            limboThread.start();
        }

        // Don't restart if killed
        return START_NOT_STICKY;
    }

    private void startVM() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        Machine machine = MachineController.getInstance().getMachine();
        Log.d(TAG, "Starting VM: " + (machine != null ? machine.getName() : "unknown"));
        setupLocks();

        // notify we started
        MachineController.getInstance().onServiceStarted();

        //set the exit code before we start
        LimboSettingsManager.setExitCode(service, Config.EXIT_UNKNOWN);

        String res = null;
        int exitCode = Config.EXIT_SUCCESS;
        String errorMsg = null;
        try {
            res = MachineController.getInstance().start();
            if (res != null) {
                if (!res.equals("VM shutdown")) {
                    ToastUtils.toastLong(service, res);
                    Log.e(TAG, res);
                    exitCode = Config.EXIT_UNKNOWN;
                    errorMsg = res;
                } else {
                    Log.d(TAG, res);
                    LimboSettingsManager.setExitCode(service, Config.EXIT_SUCCESS);
                }
            }
        } catch (Throwable t) {
            exitCode = Config.EXIT_UNKNOWN;
            errorMsg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            Log.e(TAG, "VM thread failed: " + errorMsg, t);
            ToastUtils.toastLong(service, errorMsg);
        } finally {
            if (activeVmId != null) {
                VmManager.getInstance(this).markStopped(activeVmId, exitCode, errorMsg);
            }
            cleanUp();
            limboThread = null;
            stopService();
            Log.d(TAG, "VM service stopped cleanly without System.exit(0)");
        }
    }


    public void cleanUp() {
        //XXX flush and close all file descriptors if we haven't already
        FileUtils.close_fds();
    }

    private void setUpAsForeground(String text) {
        if (MachineController.getInstance().getMachine() == null) {
            Log.w(TAG, "No Machine selected");
            return;
        }
        Intent intent = new Intent(service.getApplicationContext(), Config.clientClass);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(service.getApplicationContext(), activeNotifId, intent, pendingFlags);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel chan = new NotificationChannel(Config.notificationChannelID, Config.notificationChannelName, NotificationManager.IMPORTANCE_NONE);
            NotificationManager notifService = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (notifService != null) {
                notifService.createNotificationChannel(chan);
            }
            builder = new NotificationCompat.Builder(service, Config.notificationChannelID);
        } else {
            builder = new NotificationCompat.Builder(service, "");
        }
        mNotification = builder.setContentIntent(pi).setContentTitle(getString(R.string.app_name)).setContentText(text)
                .setSmallIcon(R.drawable.limbo)
                .setLargeIcon(BitmapFactory.decodeResource(service.getResources(), R.drawable.limbo)).build();
        mNotification.tickerText = text;
        mNotification.flags |= Notification.FLAG_ONGOING_EVENT;
        service.startForeground(activeNotifId, mNotification);
    }

    public void updateServiceNotification(String text) {
        if (builder != null) {
            builder.setContentText(text);
            mNotification = builder.build();
            NotificationManager mNotificationManager = (NotificationManager)
                    service.getApplicationContext().getSystemService(Context.NOTIFICATION_SERVICE);
            if (mNotificationManager != null) {
                mNotificationManager.notify(activeNotifId, mNotification);
            }
        }
    }

    private void setupLocks() {
        WifiManager wm = (WifiManager) service.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            mWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, Config.wifiLockTag);
            mWifiLock.setReferenceCounted(false);
        }

        PowerManager pm = (PowerManager) service.getApplicationContext().getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, Config.wakeLockTag);
            mWakeLock.setReferenceCounted(false);
        }
    }

    public void onDestroy() {
        Log.d(TAG, "Service destroyed");
        releaseLocks();
        limboThread = null;
        if (service == this) {
            service = null;
        }
        super.onDestroy();
    }

    private void releaseLocks() {
        if (mWifiLock != null && mWifiLock.isHeld()) {
            Log.d(TAG, "Release Wifi lock...");
            mWifiLock.release();
        }

        if (mWakeLock != null && mWakeLock.isHeld()) {
            Log.d(TAG, "Release Wake lock...");
            mWakeLock.release();
        }
    }

    private void stopService() {
        releaseLocks();
        if (service != null) {
            service.stopForeground(true);
            service.stopSelf();
        }
    }

    public void onTaskRemoved(Intent intent) {
        LimboSettingsManager.setExitCode(this, Config.EXIT_SUCCESS);
    }

    public interface OnStatusChangedListener {
        void onStatusChanged(MachineService service, Machine machine, MachineController.MachineStatus status);
    }
}
