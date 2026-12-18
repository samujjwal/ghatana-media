package com.ghatana.audio.video.common.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link AudioVideoMethodRbacRegistry}.
 *
 * @doc.type class
 * @doc.purpose Unit tests for the audio-video gRPC RBAC method registry
 * @doc.layer product
 * @doc.pattern TestCase
 */
@DisplayName("AudioVideoMethodRbacRegistry")
class AudioVideoMethodRbacRegistryTest {

    @Test
    @DisplayName("av:readonly cannot transcribe")
    void readonlyCannotTranscribe() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.stt.grpc.STTService/Transcribe", "av:readonly")).isFalse();
    }

    @Test
    @DisplayName("Governed STT operations require an application role")
    void governedSttOperationsRequireApplicationRole() {
        for (String operation : Set.of("Transcribe", "GetStatus", "HealthCheck")) {
            String method = "com.ghatana.audio.video.stt.grpc.STTService/" + operation;
            assertThat(AudioVideoMethodRbacRegistry.methodDisposition(method))
                    .isEqualTo(AudioVideoMethodRbacRegistry.MethodDisposition.ROLE_GRANT);
            assertThat(AudioVideoMethodRbacRegistry.isAllowed(method, "av:user")).isTrue();
            assertThat(AudioVideoMethodRbacRegistry.isAllowed(method, "av:admin")).isTrue();
            assertThat(AudioVideoMethodRbacRegistry.isAllowed(method, "av:readonly")).isFalse();
        }
    }

    @Test
    @DisplayName("av:user cannot load model")
    void userCannotLoadModel() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.stt.grpc.STTService/LoadModel", "av:user")).isFalse();
    }

    @Test
    @DisplayName("av:admin can load model")
    void adminCanLoadModel() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.stt.grpc.STTService/LoadModel", "av:admin")).isTrue();
    }

    @Test
    @DisplayName("health check is always exempt")
    void healthCheckIsExempt() {
        assertThat(AudioVideoMethodRbacRegistry.isExempt("/grpc.health.v1.Health/Check")).isTrue();
        assertThat(AudioVideoMethodRbacRegistry.isExempt("grpc.health.v1.Health/Check")).isTrue();
        assertThat(AudioVideoMethodRbacRegistry.isExempt("grpc.health.v1.Health/Watch")).isTrue();
        assertThat(AudioVideoMethodRbacRegistry.isExempt("evil.v1.AdminService/HealthCheck")).isFalse();
        assertThat(AudioVideoMethodRbacRegistry.isExempt("evil.v1.AdminService/GetStatus")).isFalse();
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("evil.v1.AdminService/GetStatus", "av:user")).isFalse();
        assertThat(AudioVideoMethodRbacRegistry.methodDisposition("/grpc.health.v1.Health/Check"))
                .isEqualTo(AudioVideoMethodRbacRegistry.MethodDisposition.STANDARD_HEALTH_EXEMPT);
        assertThat(AudioVideoMethodRbacRegistry.methodDisposition("evil.v1.AdminService/HealthCheck"))
                .isEqualTo(AudioVideoMethodRbacRegistry.MethodDisposition.UNMAPPED);
    }

    @Test
    @DisplayName("isAllowedAny with multiple roles — at least one must match")
    void allowedAnyWithMultipleRoles() {
        Set<String> roles = Set.of("viewer", "av:user");
        assertThat(AudioVideoMethodRbacRegistry.isAllowedAny("com.ghatana.audio.video.tts.grpc.TTSService/Synthesize", roles)).isTrue();
        assertThat(AudioVideoMethodRbacRegistry.isAllowedAny("com.ghatana.audio.video.tts.grpc.TTSService/RecoverStreamSynthesis", roles)).isTrue();
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.tts.grpc.TTSService/RecoverStreamSynthesis", "viewer")).isFalse();
    }

    @Test
    @DisplayName("isAllowedAny with no matching roles returns false")
    void deniedAnyWithNoMatchingRoles() {
        Set<String> roles = Set.of("viewer", "readonly");
        assertThat(AudioVideoMethodRbacRegistry.isAllowedAny("com.ghatana.audio.video.stt.grpc.STTService/LoadModel", roles)).isFalse();
    }

    @Test
    @DisplayName("role matching is independent of the default locale")
    void roleMatchingIsIndependentOfDefaultLocale() {
        Locale originalLocale = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            String method = "com.ghatana.audio.video.tts.grpc.TTSService/Synthesize";
            assertThat(AudioVideoMethodRbacRegistry.isAllowed(method, "AV:USER")).isTrue();
            assertThat(AudioVideoMethodRbacRegistry.isAllowedAny(method, Set.of("AV:USER"))).isTrue();
        } finally {
            Locale.setDefault(originalLocale);
        }
    }

    @Test
    @DisplayName("isAllowedAny ignores null role members")
    void allowedAnyIgnoresNullRoleMembers() {
        String method = "com.ghatana.audio.video.tts.grpc.TTSService/Synthesize";
        Set<String> roles = new HashSet<>();
        roles.add(null);
        assertThat(AudioVideoMethodRbacRegistry.isAllowedAny(method, roles)).isFalse();

        roles.add("av:user");
        assertThat(AudioVideoMethodRbacRegistry.isAllowedAny(method, roles)).isTrue();
    }

    @Test
    @DisplayName("null role returns false for protected method")
    void nullRoleReturnsFalse() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.tts.grpc.TTSService/Synthesize", null)).isFalse();
    }

    @Test
    @DisplayName("unregistered methods are denied instead of defaulting to any authenticated role")
    void unregisteredMethodIsDenied() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.stt.grpc.STTService/DeleteAll", "av:admin")).isFalse();
        assertThat(AudioVideoMethodRbacRegistry.isAllowedAny("com.ghatana.audio.video.stt.grpc.STTService/DeleteAll",
                Set.of("av:user", "av:admin"))).isFalse();
        assertThat(AudioVideoMethodRbacRegistry.methodDisposition(
                "com.ghatana.audio.video.stt.grpc.STTService/DeleteAll"))
                .isEqualTo(AudioVideoMethodRbacRegistry.MethodDisposition.UNMAPPED);
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("evil.v1.AdminService/Transcribe", "av:user")).isFalse();
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("Transcribe", "av:user")).isFalse();
    }

    @Test
    @DisplayName("current unbound application RPCs have explicit deny-only dispositions")
    void currentUnboundApplicationMethodsRemainExplicitlyDenied() {
        Set<String> dispositioned = AudioVideoMethodRbacRegistry.explicitlyDispositionedMethods();
        long explicitDenials = dispositioned.stream()
                .filter(method -> AudioVideoMethodRbacRegistry.methodDisposition(method)
                        == AudioVideoMethodRbacRegistry.MethodDisposition.EXPLICIT_DENY)
                .count();

        assertThat(dispositioned).hasSize(46);
        assertThat(explicitDenials).isEqualTo(27);
        assertThat(AudioVideoMethodRbacRegistry.methodDisposition(
                "com.ghatana.audio.video.tts.grpc.TTSService/CloneVoice"))
                .isEqualTo(AudioVideoMethodRbacRegistry.MethodDisposition.EXPLICIT_DENY);
        assertThat(AudioVideoMethodRbacRegistry.isAllowed(
                "com.ghatana.audio.video.tts.grpc.TTSService/CloneVoice", "av:admin")).isFalse();
    }

    @Test
    @DisplayName("ResolveSourceFrame remains explicitly denied to user and admin")
    void resolveSourceFrameRemainsExplicitlyDeniedToUserAndAdmin() {
        String method = "com.ghatana.audio.video.vision.grpc.VisionService/ResolveSourceFrame";

        assertThat(AudioVideoMethodRbacRegistry.methodDisposition(method))
                .isEqualTo(AudioVideoMethodRbacRegistry.MethodDisposition.EXPLICIT_DENY);
        assertThat(AudioVideoMethodRbacRegistry.isAllowed(method, "av:user")).isFalse();
        assertThat(AudioVideoMethodRbacRegistry.isAllowed(method, "av:admin")).isFalse();
    }

    @Test
    @DisplayName("extractSimpleName strips service prefix")
    void extractSimpleName() {
        assertThat(AudioVideoMethodRbacRegistry.extractSimpleName("com.ghatana.audio.video.stt.grpc.STTService/Transcribe"))
            .isEqualTo("Transcribe");
        assertThat(AudioVideoMethodRbacRegistry.extractSimpleName("Transcribe"))
            .isEqualTo("Transcribe");
        assertThat(AudioVideoMethodRbacRegistry.extractSimpleName(null))
            .isEmpty();
    }

    @Test
    @DisplayName("TTS synthesize is allowed for av:user")
    void ttsSynthesizeAllowed() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.tts.grpc.TTSService/Synthesize", "av:user")).isTrue();
    }

    @Test
    @DisplayName("Vision analyze is allowed for av:user")
    void visionAnalyzeAllowed() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.vision.grpc.VisionService/AnalyzeImage", "av:user")).isTrue();
    }

    @Test
    @DisplayName("Multimodal process is allowed for av:user")
    void multimodalProcessAllowed() {
        assertThat(AudioVideoMethodRbacRegistry.isAllowed("com.ghatana.audio.video.multimodal.grpc.MultimodalService/ProcessMultimodal", "av:user")).isTrue();
    }
}
