// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat.watch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.petalos.wearcompat.launcher.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Watch home: set the watch up once, then add / open / remove watch apps. */
public class WatchHomeActivity extends Activity {
    private static final int PICK_APK = 1;
    private static final int PICK_ACCOUNT = 2;
    // system bits that land in the profile; not watch apps
    private static final Set<String> HIDDEN = Set.of("com.google.android.gms", "com.android.vending", "org.petalos.wearcompat.launcher");

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private LinearLayout column;
    private TextView status;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (WatchAgentService.pendingConfirm != null) {
            Intent confirm = WatchAgentService.pendingConfirm;
            WatchAgentService.pendingConfirm = null;
            startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            finish();
            return;
        }
        // the copy inside the watch profile only exists to fire install prompts; its home screen would go
        // looking for a watch from the watch's side and find the phone. bounce
        if ("watch".equals(android.provider.Settings.Secure.getString(getContentResolver(), WatchAgentService.ROLE_SETTING))) {
            finish();
            return;
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setFitsSystemWindows(true);
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int inset = dp(20);
        column.setPadding(inset, dp(24), inset, dp(24));
        scroll.addView(column);
        setContentView(scroll);
        healWatch();
        handleIncoming(getIntent());
    }

    // a setup that died halfway (or a build update) leaves the profile without role/agent; redo it quietly
    private void healWatch() {
        UserHandle watch = WatchProfile.find(this);
        if (watch == null) return;
        worker.execute(() -> {
            try {
                String error = WatchInstaller.setup(this, watch);
                if (error != null) android.util.Log.w(WatchProfile.TAG, "watch heal: " + error);
            } catch (Exception e) {
                android.util.Log.w(WatchProfile.TAG, "watch heal failed", e);
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncoming(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!busy) render(null);
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    // ---- screens ----

    private void render(String message) {
        column.removeAllViews();
        UserHandle watch = WatchProfile.find(this);
        column.addView(text(getString(R.string.title), 30, Typeface.BOLD, R.color.text_primary, 0));
        column.addView(text(getString(watch == null ? R.string.subtitle_none : R.string.subtitle_ready), 16, Typeface.NORMAL, R.color.text_secondary, dp(8)));
        status = text(message == null ? "" : message, 14, Typeface.NORMAL, R.color.accent_text, dp(16));
        status.setVisibility(message == null ? View.GONE : View.VISIBLE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(status);
        if (watch == null) {
            renderSetup();
        } else {
            renderApps(watch);
        }
    }

    private void renderSetup() {
        LinearLayout card = card();
        ImageView glyph = new ImageView(this);
        glyph.setImageResource(R.drawable.ic_watch);
        glyph.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(glyph, new LinearLayout.LayoutParams(dp(56), dp(56)));
        card.addView(text(getString(R.string.setup_title), 20, Typeface.BOLD, R.color.text_primary, dp(16)));
        card.addView(text(getString(R.string.setup_body), 16, Typeface.NORMAL, R.color.text_secondary, dp(8)));
        Button setup = primary(getString(R.string.setup_action));
        setup.setOnClickListener(v -> setUpWatch());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        lp.topMargin = dp(24);
        card.addView(setup, lp);
        column.addView(card, cardParams(dp(24)));
    }

    private void renderApps(UserHandle watch) {
        column.addView(text(getString(R.string.apps_title), 20, Typeface.BOLD, R.color.text_primary, dp(24)));
        List<LauncherActivityInfo> apps = watchApps(watch);
        LinearLayout card = card();
        if (apps.isEmpty()) {
            card.addView(text(getString(R.string.empty_title), 16, Typeface.BOLD, R.color.text_primary, 0));
            card.addView(text(getString(R.string.empty_body), 14, Typeface.NORMAL, R.color.text_secondary, dp(8)));
        } else {
            GridLayout grid = new GridLayout(this);
            grid.setColumnCount(3);
            for (LauncherActivityInfo app : apps) grid.addView(appTile(app, watch));
            card.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        column.addView(card, cardParams(dp(12)));

        Button add = primary(getString(R.string.add_action));
        add.setOnClickListener(v -> pickApk());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        lp.topMargin = dp(24);
        column.addView(add, lp);

        Button account = new Button(this, null, android.R.attr.borderlessButtonStyle);
        account.setText(R.string.account_action);
        account.setAllCaps(false);
        account.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        account.setTextColor(getColor(R.color.accent_text));
        account.setOnClickListener(v -> pickAccount());
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        ap.topMargin = dp(12);
        column.addView(account, ap);

        Button removeWatch = new Button(this, null, android.R.attr.borderlessButtonStyle);
        removeWatch.setText(R.string.remove_watch);
        removeWatch.setAllCaps(false);
        removeWatch.setTextColor(getColor(R.color.error));
        removeWatch.setOnClickListener(v -> confirmRemoveWatch(watch));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        rp.topMargin = dp(12);
        rp.gravity = Gravity.CENTER_HORIZONTAL;
        column.addView(removeWatch, rp);
    }

    private View appTile(LauncherActivityInfo app, UserHandle watch) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(4), dp(12), dp(4), dp(12));
        tile.setMinimumHeight(dp(48));
        // round face, it's a watch app after all
        ImageView icon = new ImageView(this);
        GradientDrawable face = new GradientDrawable();
        face.setShape(GradientDrawable.OVAL);
        face.setColor(getColor(R.color.accent_container));
        icon.setBackground(face);
        icon.setPadding(dp(10), dp(10), dp(10), dp(10));
        icon.setImageDrawable(app.getIcon(getResources().getDisplayMetrics().densityDpi));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(icon, new LinearLayout.LayoutParams(dp(72), dp(72)));
        TextView label = text(String.valueOf(app.getLabel()), 13, Typeface.NORMAL, R.color.text_primary, dp(8));
        label.setGravity(Gravity.CENTER_HORIZONTAL);
        label.setMaxLines(2);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tile.addView(label, new LinearLayout.LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT));
        tile.setContentDescription(app.getLabel());
        tile.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            try {
                getSystemService(LauncherApps.class).startMainActivity(app.getComponentName(), watch, null, null);
            } catch (Exception e) {
                render(getString(R.string.open_failed, app.getLabel()));
            }
        });
        tile.setOnLongClickListener(v -> {
            confirmRemoveApp(app, watch);
            return true;
        });
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
        lp.width = 0;
        tile.setLayoutParams(lp);
        return tile;
    }

    private List<LauncherActivityInfo> watchApps(UserHandle watch) {
        List<LauncherActivityInfo> out = new ArrayList<>();
        try {
            for (LauncherActivityInfo info : getSystemService(LauncherApps.class).getActivityList(null, watch)) {
                if (isWatchApp(info)) out.add(info);
            }
        } catch (SecurityException e) {
            // profile still spinning up
        }
        out.sort((a, b) -> String.valueOf(a.getLabel()).compareToIgnoreCase(String.valueOf(b.getLabel())));
        return out;
    }

    // the profile can end up with every stock system app in it; only show stuff that's actually a watch app
    private static boolean isWatchApp(LauncherActivityInfo info) {
        String pkg = info.getComponentName().getPackageName();
        if (HIDDEN.contains(pkg)) return false;
        if (pkg.endsWith(WearApkRepacker.SUFFIX)) return true;
        String[] libs = info.getApplicationInfo().sharedLibraryFiles;
        if (libs != null) for (String lib : libs) if (lib.endsWith("petal-wear-compat.jar")) return true;
        return false;
    }

    private void showBusy(String what) {
        busy = true;
        column.removeAllViews();
        column.addView(text(getString(R.string.title), 30, Typeface.BOLD, R.color.text_primary, 0));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.accent)));
        row.addView(spinner, new LinearLayout.LayoutParams(dp(32), dp(32)));
        TextView label = text(what, 16, Typeface.NORMAL, R.color.text_secondary, 0);
        label.setPadding(dp(12), 0, 0, 0);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        row.addView(label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(24);
        column.addView(row, lp);
    }

    private void done(String message) {
        busy = false;
        render(message);
    }

    // ---- actions ----

    private void setUpWatch() {
        showBusy(getString(R.string.setting_up));
        worker.execute(() -> {
            String message;
            try {
                UserHandle watch = WatchProfile.find(this);
                if (watch == null) watch = WatchProfile.create(this, getString(R.string.app_name));
                String error = WatchInstaller.setup(this, watch);
                message = error != null ? error : null;
            } catch (Exception e) {
                Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e;
                android.util.Log.w(WatchProfile.TAG, "setup failed", cause);
                message = "Setting up the watch failed: " + cause.getMessage();
            }
            String result = message;
            main.post(() -> done(result));
        });
    }

    private void pickApk() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/vnd.android.package-archive", "application/zip", "application/octet-stream"});
        startActivityForResult(pick, PICK_APK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_APK && resultCode == RESULT_OK && data != null && data.getData() != null) install(data.getData());
        if (requestCode == PICK_ACCOUNT && resultCode == RESULT_OK && data != null) {
            String name = data.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME);
            if (name != null) importAccount(name);
        }
    }

    // system picker = the user explicitly chooses which account the watch gets
    private void pickAccount() {
        Intent pick = android.accounts.AccountManager.newChooseAccountIntent(null, null, new String[]{"com.google"},
                null, null, null, null);
        startActivityForResult(pick, PICK_ACCOUNT);
    }

    private void importAccount(String name) {
        UserHandle watch = WatchProfile.find(this);
        if (watch == null) return;
        showBusy(getString(R.string.account_busy));
        worker.execute(() -> {
            String message;
            try {
                String error = WatchInstaller.importAccount(this, watch, name);
                message = error == null ? getString(R.string.account_done, name) : getString(R.string.account_failed, error);
            } catch (Exception e) {
                message = getString(R.string.account_failed, e.getMessage());
            }
            String result = message;
            main.post(() -> done(result));
        });
    }

    private void handleIncoming(Intent intent) {
        if (intent == null) return;
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) uri = intent.getData();
        if (Intent.ACTION_SEND.equals(intent.getAction())) uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        if (uri != null) install(uri);
    }

    private void install(Uri uri) {
        UserHandle watch = WatchProfile.find(this);
        if (watch == null) {
            render(getString(R.string.setup_title) + " first.");
            return;
        }
        showBusy(getString(R.string.preparing));
        worker.execute(() -> {
            String message;
            try {
                WatchInstaller.Result r = new WatchInstaller(this).install(uri, watch);
                message = getString(r.pairedWithPhoneApp ? R.string.installed_paired : R.string.installed, r.label);
            } catch (WatchInstaller.InstallError e) {
                message = e.getMessage();
            }
            String result = message;
            main.post(() -> done(result));
        });
    }

    private void confirmRemoveApp(LauncherActivityInfo app, UserHandle watch) {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.remove_title, app.getLabel()))
                .setPositiveButton(R.string.remove_action, (d, w) -> {
                    showBusy(getString(R.string.remove_action) + "…");
                    worker.execute(() -> {
                        String error;
                        try {
                            error = WatchInstaller.uninstall(this, watch, app.getComponentName().getPackageName());
                        } catch (Exception e) {
                            error = e.getMessage();
                        }
                        String message = error != null ? error : getString(R.string.removed, app.getLabel());
                        main.post(() -> done(message));
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void confirmRemoveWatch(UserHandle watch) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.remove_watch_title)
                .setMessage(R.string.remove_watch_body)
                .setPositiveButton(R.string.remove_action, (d, w) -> {
                    showBusy(getString(R.string.remove_watch) + "…");
                    worker.execute(() -> {
                        String message;
                        try {
                            WatchProfile.remove(this, watch);
                            message = getString(R.string.watch_removed);
                        } catch (Exception e) {
                            message = e.getMessage();
                        }
                        String result = message;
                        main.post(() -> done(result));
                    });
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ---- tiny view kit, petal tokens ----

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView text(String s, int sp, int style, int color, int topMargin) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.create(style == Typeface.BOLD ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        t.setTextColor(getColor(color));
        t.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        t.setLayoutParams(lp);
        return t;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(getColor(R.color.surface));
        bg.setCornerRadius(dp(24));
        bg.setStroke(Math.max(1, dp(1) / 2), getColor(R.color.outline));
        card.setBackground(bg);
        return card;
    }

    private LinearLayout.LayoutParams cardParams(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = top;
        return lp;
    }

    private Button primary(String label) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setTextColor(getColor(R.color.on_accent));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(getColor(R.color.accent));
        bg.setCornerRadius(dp(28));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33FFFFFF), bg, null));
        return b;
    }
}
