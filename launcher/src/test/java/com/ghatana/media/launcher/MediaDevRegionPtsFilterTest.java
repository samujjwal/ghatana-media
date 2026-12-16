package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MediaDevRegionPtsFilterTest {
    @Test
    void longVariableTimestampTablesHaveBoundedExpressionDepth() {
        long[] pts = new long[MediaDevRegionEditRuntime.MAX_FRAMES];
        for (int i = 0; i < pts.length; i++) pts[i] = i * 512L + i / 7;
        String filter = MediaDevRegionEditRuntime.ptsFilter(12288, pts);
        assertThat(filter).startsWith("settb=1/12288,setpts='").endsWith("'");
        for (int i = 0; i < pts.length; i++) {
            assertThat(filter).contains("eq(N\\," + i + ")*" + pts[i]);
        }
        int depth = 0, maximum = 0;
        for (char c : filter.toCharArray()) {
            if (c == '(') maximum = Math.max(maximum, ++depth);
            if (c == ')') depth--;
        }
        assertThat(depth).isZero();
        assertThat(maximum).isLessThanOrEqualTo(11);
    }

    @Test
    void rejectsUnboundedOrMissingTimestampTables() {
        assertThatIllegalArgumentException().isThrownBy(() -> MediaDevRegionEditRuntime.ptsFilter(0, new long[]{0}));
        assertThatIllegalArgumentException().isThrownBy(() -> MediaDevRegionEditRuntime.ptsFilter(1, new long[0]));
        assertThatIllegalArgumentException().isThrownBy(() -> MediaDevRegionEditRuntime.ptsFilter(1,
                new long[MediaDevRegionEditRuntime.MAX_FRAMES + 1]));
    }
}
