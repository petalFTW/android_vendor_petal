// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.LinkedHashMap;
import java.util.Map;
import org.petalos.wearcompat.WearRouter;

public final class WearLauncherActivity extends Activity {
    @Override protected void onResume() {
        super.onResume();
        LinearLayout column = Screen.column(this);
        Screen.text(column, "Wear Compat");
        Map<String, ResolveInfo> apps = new LinkedHashMap<>();
        collect(apps, WearRouter.APP_CATEGORY, true);
        collect(apps, Intent.CATEGORY_LAUNCHER, false);
        if (apps.isEmpty()) Screen.text(column, "No launchable Wear apps installed.");
        for (ResolveInfo info : apps.values()) {
            Button button = new Button(this);
            button.setText(info.loadLabel(getPackageManager()));
            button.setOnClickListener(view -> {
                String category = info.filter != null && info.filter.hasCategory(WearRouter.APP_CATEGORY)
                        ? WearRouter.APP_CATEGORY : Intent.CATEGORY_LAUNCHER;
                Intent start = new Intent(Intent.ACTION_MAIN).addCategory(category)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .setClassName(info.activityInfo.packageName, info.activityInfo.name);
                try {
                    startActivity(start);
                } catch (ActivityNotFoundException | SecurityException e) {
                    Toast.makeText(this, "Could not open this app", Toast.LENGTH_SHORT).show();
                }
            });
            column.addView(button);
        }
    }

    private void collect(Map<String, ResolveInfo> apps, String category, boolean optedIn) {
        PackageManager pm = getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(category);
        for (ResolveInfo info : pm.queryIntentActivities(query, PackageManager.GET_RESOLVED_FILTER)) {
            String pkg = info.activityInfo.packageName;
            if (!info.activityInfo.exported || pkg.equals(getPackageName()) || apps.containsKey(pkg)) continue;
            if (optedIn || declaresWear(pm, pkg)) apps.put(pkg, info);
        }
    }

    private static boolean declaresWear(PackageManager pm, String pkg) {
        try {
            PackageInfo info = pm.getPackageInfo(pkg, PackageManager.GET_CONFIGURATIONS | PackageManager.GET_META_DATA
                    | PackageManager.GET_SHARED_LIBRARY_FILES);
            if (info.reqFeatures != null) for (FeatureInfo feature : info.reqFeatures) {
                if (PackageManager.FEATURE_WATCH.equals(feature.name)) return true;
            }
            Bundle meta = info.applicationInfo.metaData;
            if (meta != null && meta.containsKey("com.google.android.wearable.standalone")) return true;
            String[] libraries = info.applicationInfo.sharedLibraryFiles;
            if (libraries != null) for (String library : libraries) {
                if (library.endsWith("/com.google.android.wearable.jar")
                        || library.endsWith("/petal-wear-compat.jar")) return true;
            }
        } catch (PackageManager.NameNotFoundException ignored) {
            // The app was removed while refreshing the list.
        }
        return false;
    }
}
