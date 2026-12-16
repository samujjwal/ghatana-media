package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevOnlySceneGraphBindingPermissionsTest {
    @Test
    void grantsOnlyProjectWriteForTheExactBindingRoute() {
        String path = "/dev/v1/projects/project-1/scene-graphs/bindings";
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", path))
                .isEqualTo(MediaDevOnlyRoutePermissions.PROJECT_WRITE);
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("GET", path)).isNull();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("PUT", path)).isNull();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", path + "/other")).isNull();
        assertThat(MediaDevOnlyRoutePermissions.requiredPermission("POST", "/dev/v1/projects//scene-graphs/bindings")).isNull();
    }
}
