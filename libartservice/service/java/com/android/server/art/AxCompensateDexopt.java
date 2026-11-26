/*
 * Copyright (C) 2025-2026 AxionOS
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.art;

import android.content.Context;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.CancellationSignal;
import android.os.PowerManager;
import android.provider.Settings;

import com.android.server.art.model.ArtFlags;
import com.android.server.art.model.DexoptParams;
import com.android.server.art.model.DexoptResult;
import com.android.server.art.model.DexoptResult.PackageDexoptResult;
import com.android.server.art.utils.AsLog;
import com.android.server.pm.PackageManagerLocal;

import dalvik.system.DexFile;

import java.util.function.BooleanSupplier;

/** Axion's bounded verification pass, owned by ART's scheduled background job. */
final class AxCompensateDexopt {
    private static final String ENABLED_SETTING = "ax_compensate_dexopt_enabled";
    private static final int MAX_PACKAGES = 5;
    private static final int MIN_BATTERY_PERCENT = 20;
    private static final DexoptParams PARAMS = new DexoptParams.Builder("compensate_dexopt",
            ArtFlags.FLAG_FOR_PRIMARY_DEX | ArtFlags.FLAG_SKIP_IF_STORAGE_LOW
                    | ArtFlags.FLAG_FORCE_COMPILER_FILTER)
            .setCompilerFilter("verify")
            .setPriorityClass(ArtFlags.PRIORITY_BACKGROUND)
            .build();

    private AxCompensateDexopt() {}

    static void run(Context context, ArtManagerLocal art,
            PackageManagerLocal.FilteredSnapshot snapshot, DexoptResult mainResult,
            CancellationSignal cancellation) {
        if (Settings.Global.getInt(context.getContentResolver(), ENABLED_SETTING, 1) == 0) {
            return;
        }
        PowerManager power = context.getSystemService(PowerManager.class);
        BatteryManager battery = context.getSystemService(BatteryManager.class);
        // Telecom is not part of ART's system-server SDK. Defer during call audio modes.
        AudioManager audio = context.getSystemService(AudioManager.class);
        run(art, snapshot, mainResult, cancellation,
                () -> power != null && !power.isInteractive()
                        && power.getCurrentThermalStatus() < PowerManager.THERMAL_STATUS_MODERATE
                        && battery != null && battery.isCharging()
                        && battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                                >= MIN_BATTERY_PERCENT
                        && audio != null && audio.getMode() == AudioManager.MODE_NORMAL);
    }

    static void run(ArtManagerLocal art, PackageManagerLocal.FilteredSnapshot snapshot,
            DexoptResult mainResult, CancellationSignal cancellation, BooleanSupplier canRun) {
        int attempted = 0;
        int updated = 0;
        // Keep ART's usage-prioritized order and only revisit failures from its eligible workload.
        // An already-verified APK or a secondary-only failure must not cause extra compilation.
        for (PackageDexoptResult result : mainResult.getPackageDexoptResults()) {
            if (cancellation.isCanceled()) {
                break;
            }
            if (!needsVerification(snapshot, result)) {
                continue;
            }
            if (!canRun.getAsBoolean()) {
                break;
            }
            DexoptResult fallback = art.dexoptPackage(snapshot, result.getPackageName(), PARAMS,
                    cancellation);
            attempted++;
            if (fallback.getFinalStatus() == DexoptResult.DEXOPT_PERFORMED) {
                updated++;
            }
            if (attempted == MAX_PACKAGES
                    || fallback.getFinalStatus() == DexoptResult.DEXOPT_CANCELLED
                    || fallback.getPackageDexoptResults().stream()
                               .flatMap(pkg -> pkg.getDexContainerFileDexoptResults().stream())
                               .anyMatch(dex -> (dex.getExtendedStatusFlags()
                                       & DexoptResult.EXTENDED_SKIPPED_STORAGE_LOW) != 0)) {
                break;
            }
        }
        if (attempted != 0) {
            AsLog.i("Compensate dexopt verified " + updated + " of " + attempted + " packages");
        }
    }

    private static boolean needsVerification(PackageManagerLocal.FilteredSnapshot snapshot,
            PackageDexoptResult result) {
        if (result.getStatus() != DexoptResult.DEXOPT_FAILED) {
            return false;
        }
        var pkgState = snapshot.getPackageState(result.getPackageName());
        var pkg = pkgState == null ? null : pkgState.getAndroidPackage();
        if (pkg == null) {
            return false;
        }
        for (var dex : result.getDexContainerFileDexoptResults()) {
            if (dex.getStatus() != DexoptResult.DEXOPT_FAILED
                    || !DexFile.isProfileGuidedCompilerFilter(dex.getActualCompilerFilter())) {
                continue;
            }
            for (var split : pkg.getSplits()) {
                if (split.getPath().equals(dex.getDexContainerFile())) {
                    return true;
                }
            }
        }
        return false;
    }
}
