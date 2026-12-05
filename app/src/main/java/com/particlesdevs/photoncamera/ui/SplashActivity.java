package com.particlesdevs.photoncamera.ui;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;

import com.particlesdevs.photoncamera.crash.CrashActivity;
import com.particlesdevs.photoncamera.crash.CrashReports;
import com.particlesdevs.photoncamera.ui.camera.CameraActivity;
import com.particlesdevs.photoncamera.util.SecureCameraHelper;

import java.io.File;

@SuppressLint("CustomSplashScreen")
public class SplashActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Must be able to show over the keyguard for STILL_IMAGE_CAMERA_SECURE launches.
        SecureCameraHelper.applyLockscreenFlags(this);
        route(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        route(intent);
    }

    private void route(Intent source) {
        if (Intent.ACTION_MAIN.equals(source.getAction()) && !SecureCameraHelper.isDeviceLocked(this)) {
            new Thread(() -> {
                File report = CrashReports.latest(this);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || source != getIntent()) return;
                    if (report != null && !SecureCameraHelper.isDeviceLocked(this)) {
                        startActivity(new Intent(this, CrashActivity.class)
                                .putExtra(CrashActivity.EXTRA_REPORT, report.getName()));
                    } else {
                        forwardToCamera(source);
                    }
                    finish();
                });
            }, "CheckCrashReport").start();
            return;
        }
        forwardToCamera(source);
        finish();
    }

    /**
     * Forwards the launch intent (action, data, extras) so secure-camera actions
     * such as STILL_IMAGE_CAMERA_SECURE reach CameraActivity instead of being dropped.
     */
    private void forwardToCamera(Intent source) {
        Intent next = new Intent(SplashActivity.this, CameraActivity.class);
        if (source != null) {
            if (source.getAction() != null) {
                next.setAction(source.getAction());
            }
            if (source.getData() != null) {
                next.setData(source.getData());
            }
            if (source.getExtras() != null) {
                next.putExtras(source.getExtras());
            }
            next.setFlags(source.getFlags()
                    & (Intent.FLAG_ACTIVITY_FORWARD_RESULT
                    | Intent.FLAG_ACTIVITY_PREVIOUS_IS_TOP
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        }
        startActivity(next);
    }
}
