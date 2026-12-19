package org.cloud.sonic.appinfo;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

public final class AppInfo {
    private static final int ICON_SIZE = 64;

    public static void main(String[] packageNames) {
        try {
            Looper.prepareMainLooper();
            // Reuse the shell context supplied by the same scrcpy release as the Agent.
            Class.forName("com.genymobile.scrcpy.Workarounds").getMethod("apply").invoke(null);
            Context context = (Context) Class.forName("com.genymobile.scrcpy.FakeContext")
                    .getMethod("get").invoke(null);
            PackageManager manager = context.getPackageManager();
            for (String packageName : packageNames) {
                try {
                    System.out.println(readInfo(manager, packageName));
                } catch (Exception e) {
                    // A package may be removed while the list is loading. Keep the other results.
                    System.err.println("Could not read " + packageName + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            e.printStackTrace(System.err);
            System.exit(1);
        }
        System.exit(0);
    }

    private static JSONObject readInfo(PackageManager manager, String packageName) throws Exception {
        PackageInfo app = manager.getPackageInfo(packageName, 0);
        JSONObject result = new JSONObject();
        result.put("packageName", packageName);
        result.put("appName", manager.getApplicationLabel(app.applicationInfo).toString());
        result.put("versionName", app.versionName);
        result.put("versionCode", Long.toString(app.getLongVersionCode()));
        try {
            result.put("appIcon", encodeIcon(manager.getApplicationIcon(app.applicationInfo)));
        } catch (RuntimeException e) {
            // Unreadable icon resources should not hide the app name and version.
            System.err.println("Could not render icon for " + packageName + ": " + e.getMessage());
        }
        return result;
    }

    private static String encodeIcon(Drawable icon) {
        Bitmap image = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
        try {
            icon.setBounds(0, 0, ICON_SIZE, ICON_SIZE);
            icon.draw(new Canvas(image));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            return image.compress(Bitmap.CompressFormat.PNG, 100, output)
                    ? Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                    : null;
        } finally {
            image.recycle();
        }
    }
}
