/*
 * Copyright (C) 2026 The Android Open Source Project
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
package com.android.server.art;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.Mockito.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.same;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import android.os.CancellationSignal;

import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import com.android.server.art.model.ArtFlags;
import com.android.server.art.model.DexoptParams;
import com.android.server.art.model.DexoptResult;
import com.android.server.art.model.DexoptResult.DexContainerFileDexoptResult;
import com.android.server.art.model.DexoptResult.PackageDexoptResult;
import com.android.server.pm.PackageManagerLocal;
import com.android.server.pm.pkg.AndroidPackage;
import com.android.server.pm.pkg.AndroidPackageSplit;
import com.android.server.pm.pkg.PackageState;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

@SmallTest
@RunWith(AndroidJUnit4.class)
public class AxCompensateDexoptTest {
    private final ArtManagerLocal mArt = mock(ArtManagerLocal.class);
    private final PackageManagerLocal.FilteredSnapshot mSnapshot =
            mock(PackageManagerLocal.FilteredSnapshot.class);
    private final CancellationSignal mCancellation = new CancellationSignal();

    @Test
    public void verifiesOnlyEligibleFailuresInArtOrderAndCapsAttempts() {
        List<PackageDexoptResult> packages = new ArrayList<>();
        packages.add(failed("verify-failure", "verify", true));
        packages.add(failed("secondary-only", "speed-profile", false));
        packages.add(PackageDexoptResult.create("successful", List.of(),
                DexoptResult.DEXOPT_PERFORMED));
        for (int i = 0; i < 6; i++) {
            packages.add(failed("eligible" + i, "speed-profile", true));
        }
        when(mArt.dexoptPackage(any(), any(), any(), any())).thenReturn(DexoptResult.create());

        run(packages);

        var calls = inOrder(mArt);
        var params = ArgumentCaptor.forClass(DexoptParams.class);
        for (int i = 0; i < 5; i++) {
            calls.verify(mArt).dexoptPackage(same(mSnapshot), eq("eligible" + i), params.capture(),
                    same(mCancellation));
        }
        verifyNoMoreInteractions(mArt);
        assertThat(params.getValue().getCompilerFilter()).isEqualTo("verify");
        assertThat(params.getValue().getPriorityClass()).isEqualTo(ArtFlags.PRIORITY_BACKGROUND);
        assertThat(params.getValue().getFlags()).isEqualTo(ArtFlags.FLAG_FOR_PRIMARY_DEX
                | ArtFlags.FLAG_SKIP_IF_STORAGE_LOW | ArtFlags.FLAG_FORCE_COMPILER_FILTER);
    }

    @Test
    public void doesNotVerifyWhileGatedOrCancelled() {
        List<PackageDexoptResult> packages = List.of(failed("p", "speed-profile", true));
        AxCompensateDexopt.run(mArt, mSnapshot, result(packages), mCancellation, () -> false);
        mCancellation.cancel();
        run(packages);
        verifyNoInteractions(mArt);
    }

    @Test
    public void lowStorageStopsFurtherPackages() {
        List<PackageDexoptResult> packages = List.of(failed("first", "speed-profile", true),
                failed("second", "speed-profile", true));
        var skipped = DexContainerFileDexoptResult.create("/first.apk", true, "arm64", "verify",
                DexoptResult.DEXOPT_SKIPPED, 0, 0, 0, 0,
                DexoptResult.EXTENDED_SKIPPED_STORAGE_LOW, List.of());
        when(mArt.dexoptPackage(same(mSnapshot), eq("first"), any(), same(mCancellation)))
                .thenReturn(result(List.of(PackageDexoptResult.create("first", List.of(skipped),
                        null))));

        run(packages);

        var calls = inOrder(mArt);
        calls.verify(mArt).dexoptPackage(same(mSnapshot), eq("first"), any(), same(mCancellation));
        verifyNoMoreInteractions(mArt);
    }

    private PackageDexoptResult failed(String packageName, String filter, boolean primary) {
        String path = "/" + packageName + ".apk";
        var split = mock(AndroidPackageSplit.class);
        var pkg = mock(AndroidPackage.class);
        var pkgState = mock(PackageState.class);
        when(split.getPath()).thenReturn(path);
        when(pkg.getSplits()).thenReturn(List.of(split));
        when(pkgState.getAndroidPackage()).thenReturn(pkg);
        when(mSnapshot.getPackageState(packageName)).thenReturn(pkgState);
        var dex = DexContainerFileDexoptResult.create(primary ? path : "/data/secondary.dex", true,
                "arm64", filter, DexoptResult.DEXOPT_FAILED);
        return PackageDexoptResult.create(packageName, List.of(dex), null);
    }

    private void run(List<PackageDexoptResult> packages) {
        AxCompensateDexopt.run(mArt, mSnapshot, result(packages), mCancellation, () -> true);
    }

    private static DexoptResult result(List<PackageDexoptResult> packages) {
        return DexoptResult.create("speed-profile", ReasonMapping.REASON_BG_DEXOPT, packages, null);
    }
}
