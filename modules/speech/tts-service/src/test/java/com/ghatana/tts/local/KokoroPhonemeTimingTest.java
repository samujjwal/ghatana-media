package com.ghatana.tts.local;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KokoroPhonemeTimingTest {
    private static String header(String textHash, String wavHash, String spans) {
        String json = "{\"schema\":\"kokoro-token-duration-v1\",\"sampleRate\":24000,"
                + "\"voice\":\"ef_dora\",\"textSha256\":\"" + textHash + "\",\"wavSha256\":\"" + wavHash
                + "\",\"spans\":" + spans + "}";
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void verifiesExactInputsAndRejectsInvalidOrOverlappingSpans() throws Exception {
        byte[] wav = {1, 2, 3};
        String textHash = "b221d9dbb083a7f33428d7c2a3c3198ae925614d70210e28716ccaa7cd4ddb79";
        String wavHash = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81";
        String good = header(textHash, wavHash, "[[\"h\",600,1200],[\"o\",1200,1800]]");
        var timing = KokoroPhonemeTiming.decode(good, "hola", "ef_dora", wav, 2400);
        assertThat(timing.spans()).hasSize(2);
        assertThat(KokoroPhonemeTiming.decode(null, "hola", "ef_dora", wav, 2400)).isNull();
        assertThatThrownBy(() -> KokoroPhonemeTiming.decode(good, "other", "ef_dora", wav, 2400))
                .isInstanceOf(LocalTtsException.class);
        assertThatThrownBy(() -> KokoroPhonemeTiming.decode(good, "hola", "ef_dora", new byte[]{4}, 2400))
                .isInstanceOf(LocalTtsException.class);
        assertThatThrownBy(() -> KokoroPhonemeTiming.decode(good, "hola", "am_michael", wav, 2400))
                .isInstanceOf(LocalTtsException.class);
        for (String spans : new String[]{"[[\"h\",600,1800],[\"o\",1200,2400]]",
                "[[\"h\",600,3000]]", "[[\"h\",601,1200]]", "[]"}) {
            assertThatThrownBy(() -> KokoroPhonemeTiming.decode(header(textHash, wavHash, spans),
                    "hola", "ef_dora", wav, 2400)).isInstanceOf(LocalTtsException.class);
        }
    }

    @Test
    void validatesOptionalWordRangesAgainstThePhonemeSpans() throws Exception {
        byte[] wav = {1, 2, 3};
        String textHash = "b221d9dbb083a7f33428d7c2a3c3198ae925614d70210e28716ccaa7cd4ddb79";
        String wavHash = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81";
        String encoded = header(textHash, wavHash, "[[\"h\",600,1200],[\"o\",1200,1800]]");
        String json = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        var good = Base64.getEncoder().encodeToString((json.substring(0, json.length() - 1)
                + ",\"words\":[[\"hola\",0,2]]}").getBytes(StandardCharsets.UTF_8));
        assertThat(KokoroPhonemeTiming.decode(good, "hola", "ef_dora", wav, 2400).words())
                .containsExactly(new KokoroPhonemeTiming.Word("hola", 0, 2));
        for (String words : new String[]{"[[\"hola\",-1,2]]", "[[\"hola\",0,3]]",
                "[[\"hola\",0,2],[\"again\",1,2]]", "[[\"two words\",0,2]]"}) {
            var invalid = Base64.getEncoder().encodeToString((json.substring(0, json.length() - 1)
                    + ",\"words\":" + words + "}").getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> KokoroPhonemeTiming.decode(invalid, "hola", "ef_dora", wav, 2400))
                    .isInstanceOf(LocalTtsException.class);
        }
    }
}
