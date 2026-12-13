package com.particlesdevs.photoncamera.ui.settings.custompreferences;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.preference.Preference;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.particlesdevs.photoncamera.settings.annotations.TunableAction;
import com.particlesdevs.photoncamera.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Button generated from an annotated static action, with optional confirmation. */
public class TunableActionPreference extends Preference {
    // Keep initial reads, confirmed actions and subsequent refreshes in order.
    private static final Executor WORKER = Executors.newSingleThreadExecutor(r -> new Thread(r, "TunableAction"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Method method;
    private final TunableAction action;

    public TunableActionPreference(Context context, Method method, TunableAction action) {
        super(context);
        this.method = method;
        this.action = action;
        setPersistent(false);
        setIconSpaceReserved(false);
        setTitle(action.title());
        setSummary(action.description());
        setOnPreferenceClickListener(preference -> {
            if (!isEnabled()) return true;
            if (action.confirmation().isEmpty()) {
                execute();
            } else {
                new MaterialAlertDialogBuilder(context)
                        .setTitle(action.title())
                        .setMessage(action.confirmation())
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> execute())
                        .show();
            }
            return true;
        });
    }

    @Override public void onAttached() {
        super.onAttached();
        if (!action.summaryMethod().isEmpty()) WORKER.execute(this::refreshSummary);
    }

    private void refreshSummary() {
        if (action.summaryMethod().isEmpty()) return;
        try {
            Method summary = method.getDeclaringClass().getMethod(action.summaryMethod());
            if (!Modifier.isStatic(summary.getModifiers()) || summary.getReturnType() != String.class)
                throw new IllegalArgumentException("Expected public static String summary method");
            String text = (String) summary.invoke(null);
            main.post(() -> setSummary(text));
        } catch (Exception e) {
            Log.e("TunableAction", "Failed: " + action.summaryMethod(), e);
            main.post(() -> setSummary(action.description()));
        }
    }

    private void execute() {
        if (!isEnabled()) return;
        setEnabled(false);
        Context applicationContext = getContext().getApplicationContext();
        WORKER.execute(() -> {
            String message;
            try {
                method.invoke(null);
                message = action.successMessage();
            } catch (Exception e) {
                Throwable cause = e instanceof InvocationTargetException ? e.getCause() : e;
                Log.e("TunableAction", "Failed: " + method.getName(), cause);
                message = action.failureMessage();
            }
            refreshSummary();
            String result = message;
            main.post(() -> {
                setEnabled(true);
                Toast.makeText(applicationContext, result, Toast.LENGTH_SHORT).show();
            });
        });
    }
}
