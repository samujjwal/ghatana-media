package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevAnimationPermissionsTest {
    @Test
    void canonicalAnimationResultReadIsDevOnlyAndRequiresProjectRead() {
        String resultPath = "/dev/v1/animation-jobs/job-1/result";

        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", resultPath))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_READ);
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", resultPath)).isNull();
        assertThat(MediaRouteManifest.requiredPermission("GET", resultPath)).isNull();
    }
}
