/*
 * Copyright (C) 2026 ZeroOne OS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.axdualapps;

import android.Manifest;
import android.app.AppGlobals;
import android.companion.virtual.VirtualDeviceManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManagerInternal;
import android.content.pm.PermissionInfo;
import android.os.Binder;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.permission.IOnPermissionsChangeListener;
import android.permission.IPermissionManager;
import android.permission.PermissionManager.PermissionState;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;
import com.android.server.LocalServices;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Gives a cloned app the runtime permissions its original already holds.
 *
 * A clone starts with no runtime permissions, so it asks for each one again, and an app that
 * cannot handle that flow fails right away. This copies every runtime permission the owner's
 * copy holds when the clone is made, at boot, and whenever the owner's grants change.
 *
 * It only grants: a permission the user granted to the clone alone is never taken away.
 */
final class AxDualPermissionSync {
    private static final String TAG = "AxDualAppsService";

    private static final int OWNER_USER_ID = UserHandle.USER_SYSTEM;
    private static final int CLONE_USER_ID = AxDualUserHelper.DUAL_APPS_USER_ID;
    private static final int SYSTEM_UID = android.os.Process.SYSTEM_UID;
    private static final String DEVICE = VirtualDeviceManager.PERSISTENT_DEVICE_ID_DEFAULT;

    // These record the user's own choice, so the clone keeps the grant like the original does
    private static final int USER_FLAGS =
            PackageManager.FLAG_PERMISSION_USER_SET | PackageManager.FLAG_PERMISSION_USER_FIXED;

    // A restricted permission is granted only when allowlisted for that user
    private static final int[] ALLOWLISTS = {
        PackageManager.FLAG_PERMISSION_WHITELIST_SYSTEM,
        PackageManager.FLAG_PERMISSION_WHITELIST_UPGRADE,
        PackageManager.FLAG_PERMISSION_WHITELIST_INSTALLER,
    };

    private final IOnPermissionsChangeListener mListener =
            new IOnPermissionsChangeListener.Stub() {
                @Override
                public void onPermissionsChanged(int uid, String persistentDeviceId) {
                    // Our own grants in the clone land here too: only the owner's count
                    if (UserHandle.getUserId(uid) != OWNER_USER_ID) {
                        return;
                    }
                    if (persistentDeviceId != null && !DEVICE.equals(persistentDeviceId)) {
                        return;
                    }
                    BackgroundThread.getHandler().post(() -> syncUid(uid));
                }
            };

    private boolean mStarted;

    /** Copies every clone's permissions and then follows the owner's changes. */
    void start() {
        if (mStarted) {
            return;
        }
        IPermissionManager pm = permissionManager();
        if (pm == null) {
            Slog.w(TAG, "permission sync: no permission manager");
            return;
        }
        long identity = Binder.clearCallingIdentity();
        try {
            pm.addOnPermissionsChangeListener(mListener);
            mStarted = true;
        } catch (Exception e) {
            Slog.e(TAG, "permission sync: cannot listen for changes", e);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        BackgroundThread.getHandler().post(this::syncAll);
    }

    private void syncAll() {
        PackageManagerInternal pmi = LocalServices.getService(PackageManagerInternal.class);
        if (pmi == null) {
            return;
        }
        List<ApplicationInfo> apps;
        long identity = Binder.clearCallingIdentity();
        try {
            apps = pmi.getInstalledApplications(0L, CLONE_USER_ID, SYSTEM_UID);
        } catch (Exception e) {
            Slog.e(TAG, "permission sync: cannot list clone apps", e);
            return;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        if (apps == null) {
            return;
        }
        for (ApplicationInfo app : apps) {
            syncPackage(app.packageName);
        }
    }

    private void syncUid(int uid) {
        PackageManagerInternal pmi = LocalServices.getService(PackageManagerInternal.class);
        if (pmi == null) {
            return;
        }
        String[] packages;
        long identity = Binder.clearCallingIdentity();
        try {
            packages = AppGlobals.getPackageManager().getPackagesForUid(uid);
        } catch (Exception e) {
            return;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        if (packages == null) {
            return;
        }
        for (String pkg : packages) {
            if (isInstalledInClone(pmi, pkg)) {
                syncPackage(pkg);
            }
        }
    }

    private static boolean isInstalledInClone(PackageManagerInternal pmi, String pkg) {
        long identity = Binder.clearCallingIdentity();
        try {
            return pmi.getApplicationInfo(pkg, 0L, SYSTEM_UID, CLONE_USER_ID) != null;
        } catch (Exception e) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    /** Grants the clone of {@code pkg} each runtime permission the owner's copy holds. */
    void syncPackage(String pkg) {
        IPermissionManager pm = permissionManager();
        if (pm == null || pkg == null) {
            return;
        }
        long identity = Binder.clearCallingIdentity();
        try {
            Map<String, PermissionState> owner = pm.getAllPermissionStates(pkg, DEVICE, OWNER_USER_ID);
            Map<String, PermissionState> clone = pm.getAllPermissionStates(pkg, DEVICE, CLONE_USER_ID);
            if (owner == null || owner.isEmpty() || clone == null || clone.isEmpty()) {
                return;
            }
            // A background permission is granted only after its foreground one
            List<String> names = new ArrayList<>(owner.keySet());
            names.sort((a, b) -> Boolean.compare(isBackground(a), isBackground(b)));

            List<List<String>> allowlists = null;
            int granted = 0;
            for (String name : names) {
                PermissionState o = owner.get(name);
                PermissionState c = clone.get(name);
                if (o == null || !o.isGranted() || c == null || c.isGranted()) {
                    continue;
                }
                PermissionInfo info = pm.getPermissionInfo(name, "android", 0);
                if (info == null || info.getProtection() != PermissionInfo.PROTECTION_DANGEROUS) {
                    continue;
                }
                try {
                    if (info.isRestricted()) {
                        if (allowlists == null) {
                            allowlists = new ArrayList<>(ALLOWLISTS.length);
                            for (int flag : ALLOWLISTS) {
                                List<String> list = pm.getAllowlistedRestrictedPermissions(pkg, flag,
                                        OWNER_USER_ID);
                                allowlists.add(list != null ? list : new ArrayList<>());
                            }
                        }
                        for (int i = 0; i < ALLOWLISTS.length; i++) {
                            if (allowlists.get(i).contains(name)) {
                                pm.addAllowlistedRestrictedPermission(pkg, name, ALLOWLISTS[i],
                                        CLONE_USER_ID);
                            }
                        }
                    }
                    pm.grantRuntimePermission(pkg, name, DEVICE, CLONE_USER_ID);
                    int userFlags = o.getFlags() & USER_FLAGS;
                    if (userFlags != 0) {
                        pm.updatePermissionFlags(pkg, name, USER_FLAGS, userFlags, false, DEVICE,
                                CLONE_USER_ID);
                    }
                    granted++;
                } catch (SecurityException | IllegalArgumentException e) {
                    // Fixed by policy or not grantable in a profile: leave it to the user
                    Slog.w(TAG, "permission sync: " + pkg + " " + name + ": " + e.getMessage());
                }
            }
            if (granted > 0) {
                Slog.i(TAG, "permission sync: " + pkg + " got " + granted + " permission(s)");
            }
        } catch (Exception e) {
            Slog.e(TAG, "permission sync failed for " + pkg, e);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static boolean isBackground(String name) {
        return Manifest.permission.ACCESS_BACKGROUND_LOCATION.equals(name)
                || Manifest.permission.BODY_SENSORS_BACKGROUND.equals(name);
    }

    private static IPermissionManager permissionManager() {
        return IPermissionManager.Stub.asInterface(ServiceManager.getService("permissionmgr"));
    }
}
