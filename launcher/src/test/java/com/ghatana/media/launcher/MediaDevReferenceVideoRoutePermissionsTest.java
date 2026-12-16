package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevReferenceVideoRoutePermissionsTest {
    @Test
    void videoAndSpatialCancellationRequireExactWriteRoutes() {
        String video = "/dev/v1/reference-scenes/runs/run-1/candidate-videos";
        String continuity = "/dev/v1/reference-scenes/candidate-videos/video-1/continuity";
        String cancellation = "/dev/v1/spatial/exports/cancellations";
        for (String path : new String[] {video, continuity, cancellation}) {
            assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", path))
                    .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_WRITE);
            assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", path))
                    .isNotEqualTo(MediaDevOnlyRoutePermissions.PROJECT_WRITE);
            assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", path + "/extra")).isNull();
        }
    }
}
