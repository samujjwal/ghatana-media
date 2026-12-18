package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevAnimatedDubPermissionsTest {
    @Test
    void onlyExactAnimatedDubRoutesReceiveDevPermissions() {
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", "/dev/v1/dubs/animate"))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_WRITE);
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", "/dev/v1/dubs/animate/output-id"))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_READ);
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", "/dev/v1/dubs/animate/output-id")).isNull();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", "/dev/v1/dubs/animate/output-id/extra")).isNull();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("PUT", "/dev/v1/dubs/animate")).isNull();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", "/dev/v1/dubs/animate-other")).isNull();
    }
}
