package com.particlesdevs.photoncamera.crash;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.particlesdevs.photoncamera.BuildConfig;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class CrashReports {
    private static final String TAG = "CrashReports";
    private static final String PREFIX = "PhotonCamera-crash-";

    private CrashReports() {}

    public static boolean isRecoveryProcess(Context context) {
        String recovery = context.getPackageName() + ":recovery";
        if (Build.VERSION.SDK_INT >= 28) return recovery.equals(Application.getProcessName());
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        List<ActivityManager.RunningAppProcessInfo> processes = manager.getRunningAppProcesses();
        if (processes != null) {
            for (ActivityManager.RunningAppProcessInfo process : processes) {
                if (process.pid == Process.myPid()) return recovery.equals(process.processName);
            }
        }
        return false;
    }

    public static void install(Context context) {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            private boolean recorded;

            @Override
            public synchronized void uncaughtException(Thread thread, Throwable error) {
                try {
                    if (!recorded) {
                        recorded = true;
                        save(context, System.currentTimeMillis(), Process.myPid(), writer -> {
                            writer.println("Thread: " + thread.getName());
                            error.printStackTrace(writer);
                        });
                    }
                } catch (Throwable failure) {
                    Log.e(TAG, "Could not save crash report", failure);
                } finally {
                    previous.uncaughtException(thread, error);
                }
            }
        });
    }

    private interface Details {
        void write(PrintWriter writer);
    }

    static File directory(Context context) {
        return new File(context.getNoBackupFilesDir(), "crashes");
    }

    private static File save(Context context, long timestamp, int pid, Details details) throws IOException {
        File dir = directory(context);
        Files.createDirectories(dir.toPath());
        File report = new File(dir, PREFIX + timestamp + ".txt");
        File temp = File.createTempFile("writing", ".tmp", dir);
        try {
            try (PrintWriter out = new PrintWriter(temp, "UTF-8")) {
                out.println("PhotonCamera " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");
                out.println(Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE);
                out.println(Instant.ofEpochMilli(timestamp) + ", PID " + pid);
                details.write(out);
                out.println("\nRecent app logs");
                if (out.checkError()) throw new IOException("Failed to write crash details");
            }
            // Publish the exception before asking logcat for optional diagnostics.
            Files.move(temp.toPath(), report.toPath(), StandardCopyOption.ATOMIC_MOVE);
            java.lang.Process logs = new ProcessBuilder("logcat", "-d", "--pid=" + pid,
                    "-t", "300", "-v", "threadtime").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(report)).start();
            try {
                logs.waitFor(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                logs.destroyForcibly();
            }
        } catch (IOException e) {
            if (!report.isFile()) throw e;
            Log.w(TAG, "Could not collect recent logs", e);
        } finally {
            temp.delete();
        }
        return report;
    }

    public static File latest(Context context) {
        if (Build.VERSION.SDK_INT >= 30) recoverNativeCrash(context);
        File[] reports = directory(context).listFiles((dir, name) ->
                name.startsWith(PREFIX) && name.endsWith(".txt"));
        if (reports == null || reports.length == 0) return null;
        File latest = reports[0];
        for (File report : reports) {
            if (report.getName().compareTo(latest.getName()) > 0) latest = report;
        }
        for (File report : reports) {
            if (!report.equals(latest)) dismiss(report);
        }
        return latest;
    }

    static File tombstone(File report) {
        return new File(report.getParentFile(), report.getName() + ".pb");
    }

    static void dismiss(File report) {
        tombstone(report).delete();
        report.delete();
    }

    @RequiresApi(30)
    private static void recoverNativeCrash(Context context) {
        try {
            ActivityManager manager = context.getSystemService(ActivityManager.class);
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(null, 0, 16)) {
                if (!context.getPackageName().equals(exit.getProcessName())) continue;
                if (exit.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                    long timestamp = exit.getTimestamp();
                    SharedPreferences prefs = context.getSharedPreferences("recovery", 0);
                    if (timestamp > prefs.getLong("lastNativeCrash", 0)) {
                        File report = save(context, timestamp, exit.getPid(), out ->
                                out.println("Native crash: " + exit.getDescription() + " (status " + exit.getStatus() + ")"));
                        if (Build.VERSION.SDK_INT >= 31) {
                            try (InputStream trace = exit.getTraceInputStream()) {
                                if (trace != null) Files.copy(trace, tombstone(report).toPath(),
                                        StandardCopyOption.REPLACE_EXISTING);
                            } catch (IOException e) {
                                tombstone(report).delete();
                                Log.w(TAG, "Native tombstone unavailable", e);
                            }
                        }
                        prefs.edit().putLong("lastNativeCrash", timestamp).commit();
                    }
                }
                break;
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Could not recover native crash", e);
        }
    }
}
