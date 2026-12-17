// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat.watch;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The watch is a profile user of type org.petalos.profile.WATCH. Finding it, making it, talking to its agent. */
final class WatchProfile {
    static final String TAG = "PetalWatch";
    static final String USER_TYPE = "org.petalos.profile.WATCH";
    // builds without the watch profile overlay: plain managed profile, told apart by its name
    static final String FALLBACK_TYPE = "android.os.usertype.profile.MANAGED";
    static final String FALLBACK_NAME = "Watch";
    // what the watch user needs to be a watch: us (agent), microG (the node), its companion + gsf
    static final String[] NEEDED = {"org.petalos.wearcompat.launcher", "com.google.android.gms", "com.android.vending", "com.google.android.gsf"};

    private WatchProfile() {
    }

    static int userId(UserHandle user) {
        return user.hashCode(); // == getIdentifier(), which is hidden
    }

    static boolean isWatchUser(Context context) {
        return isWatch(context, userId(Process.myUserHandle()));
    }

    private static boolean isWatch(Context context, int userId) {
        String type = userType(context, userId);
        if (USER_TYPE.equals(type)) return true;
        return FALLBACK_TYPE.equals(type) && FALLBACK_NAME.equals(userName(context, userId));
    }

    private static String userName(Context context, int userId) {
        try {
            UserManager um = context.getSystemService(UserManager.class);
            Object info = UserManager.class.getMethod("getUserInfo", int.class).invoke(um, userId);
            return info == null ? null : (String) info.getClass().getField("name").get(info);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean watchTypeSupported(Context context) {
        try {
            UserManager um = context.getSystemService(UserManager.class);
            // false for a type the build never defined, which is exactly what we want to know
            return Boolean.TRUE.equals(UserManager.class.getMethod("isUserTypeEnabled", String.class).invoke(um, USER_TYPE));
        } catch (Exception e) {
            return false;
        }
    }

    /** our watch profile, or null when there isn't one yet */
    static UserHandle find(Context context) {
        UserManager um = context.getSystemService(UserManager.class);
        int me = userId(Process.myUserHandle());
        // we ARE the watch: there's no watch to find from here
        try {
            if ("watch".equals(android.provider.Settings.Secure.getString(context.getContentResolver(), WatchAgentService.ROLE_SETTING))) return null;
        } catch (Exception ignored) {
        }
        UserHandle only = null;
        int others = 0;
        boolean typesReadable = userType(context, me) != null;
        for (UserHandle user : um.getUserProfiles()) {
            if (userId(user) == me) continue;
            if (isWatch(context, userId(user))) return user;
            if (userId(user) < me) continue; // a profile's parent is never the watch
            others++;
            only = user;
        }
        // adb-installed (not preinstalled) builds can't read user types; the lone extra profile is the
        // one we made over adb. two or more = ambiguous, don't guess
        return !typesReadable && others == 1 ? only : null;
    }

    private static String userType(Context context, int userId) {
        try {
            UserManager um = context.getSystemService(UserManager.class);
            Object info = UserManager.class.getMethod("getUserInfo", int.class).invoke(um, userId);
            return info == null ? null : (String) info.getClass().getField("userType").get(info);
        } catch (Exception e) {
            Log.d(TAG, "can't read user type of " + userId + " (no MANAGE_USERS)");
            return null;
        }
    }

    /** creates + starts the profile. blocking, call off the main thread */
    static UserHandle create(Context context, String name) throws Exception {
        UserManager um = context.getSystemService(UserManager.class);
        Method create = UserManager.class.getMethod("createProfile", String.class, String.class, java.util.Set.class);
        boolean native_ = watchTypeSupported(context);
        UserHandle user = (UserHandle) create.invoke(um, native_ ? name : FALLBACK_NAME, native_ ? USER_TYPE : FALLBACK_TYPE, java.util.Collections.emptySet());
        if (user == null) throw new IllegalStateException("system refused to create the watch profile");
        start(context, user);
        installNeeded(context, user);
        return user;
    }

    /** not every build pre-installs system/updated apps into a new profile; pull them in ourselves */
    static void installNeeded(Context context, UserHandle user) {
        android.content.pm.PackageManager pm = context.getPackageManager();
        for (String pkg : NEEDED) {
            try {
                // hidden, needs INTERACT_ACROSS_USERS_FULL: platform-signed builds have it, that's the point
                Object r = android.content.pm.PackageManager.class.getMethod("installExistingPackageAsUser", String.class, int.class)
                        .invoke(pm, pkg, userId(user));
                Log.d(TAG, "install-existing " + pkg + " into the watch: " + r);
            } catch (Exception e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                Log.w(TAG, "install-existing " + pkg + " into the watch failed: " + cause);
            }
        }
    }

    static void start(Context context, UserHandle user) {
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            ActivityManager.class.getMethod("startProfile", UserHandle.class).invoke(am, user);
        } catch (Exception e) {
            Log.w(TAG, "startProfile failed (startWithParent covers the next boot anyway)", e);
        }
    }

    static void remove(Context context, UserHandle user) throws Exception {
        UserManager um = context.getSystemService(UserManager.class);
        Object ok = UserManager.class.getMethod("removeUser", UserHandle.class).invoke(um, user);
        if (!Boolean.TRUE.equals(ok)) throw new IllegalStateException("couldn't remove the watch profile");
    }

    /** bind our own agent inside the profile. same app across users = allowed for a non-exported service */
    static Agent connect(Context context, UserHandle user, long timeoutMs) throws Exception {
        // a profile we just started isn't unlocked yet, and our agent isn't direct-boot aware
        UserManager um = context.getSystemService(UserManager.class);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!um.isUserUnlocked(user)) {
            if (System.currentTimeMillis() > deadline) throw new IllegalStateException("watch profile didn't unlock");
            Thread.sleep(250);
        }
        Agent agent = new Agent(context);
        Intent intent = new Intent().setClassName(context.getPackageName(), WatchAgentService.class.getName());
        Method bind = Context.class.getMethod("bindServiceAsUser", Intent.class, ServiceConnection.class, int.class, UserHandle.class);
        boolean bound = (Boolean) bind.invoke(context, intent, agent, Context.BIND_AUTO_CREATE, user);
        if (!bound) {
            agent.close();
            throw new IllegalStateException("the Watch app isn't installed in the watch profile");
        }
        if (!agent.ready.await(timeoutMs, TimeUnit.MILLISECONDS) || agent.binder == null) {
            agent.close();
            throw new IllegalStateException("watch profile didn't answer");
        }
        return agent;
    }

    static final class Agent implements ServiceConnection, AutoCloseable {
        private final Context context;
        final CountDownLatch ready = new CountDownLatch(1);
        volatile IBinder binder;

        Agent(Context context) {
            this.context = context;
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            binder = service;
            ready.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            binder = null;
        }

        @Override
        public void onNullBinding(ComponentName name) {
            ready.countDown();
        }

        @Override
        public void close() {
            try {
                context.unbindService(this);
            } catch (Exception ignored) {
            }
        }
    }
}
