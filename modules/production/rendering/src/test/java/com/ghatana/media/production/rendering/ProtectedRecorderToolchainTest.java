package com.ghatana.media.production.rendering;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProtectedRecorderToolchainTest {
    @TempDir Path tempDir;

    @Test
    void onlyStaticElfExecutableHeadersWithAnExecutableLoadAreAccepted() throws IOException {
        ProtectedRecorderToolchain.requireStaticElf(elf("static", 0));
        assertThatThrownBy(() -> ProtectedRecorderToolchain.requireStaticElf(elf("interpreter", 3)))
                .isInstanceOf(IOException.class).hasMessageContaining("independently loaded components");
        assertThatThrownBy(() -> ProtectedRecorderToolchain.requireStaticElf(elf("dynamic", 2)))
                .isInstanceOf(IOException.class).hasMessageContaining("independently loaded components");

        Path script = Files.writeString(tempDir.resolve("script"), "#!/bin/sh\n" + "#".repeat(60));
        assertThatThrownBy(() -> ProtectedRecorderToolchain.requireStaticElf(script))
                .isInstanceOf(IOException.class).hasMessageContaining("must be ELF");
    }

    @Test
    void mutablePathCannotProveAnOtherwisePinnedTool() throws IOException {
        Path executable = elf("writable", 0);
        String pin = RecorderToolchainMeasurement.sha256File(executable);
        assertThatThrownBy(() -> ProtectedRecorderToolchain.prove(executable, executable, pin, pin))
                .isInstanceOf(IOException.class);
    }

    private Path elf(String name, int secondProgramType) throws IOException {
        int headerSize = 64;
        int programSize = 56;
        ByteBuffer bytes = ByteBuffer.allocate(headerSize + 2 * programSize);
        bytes.putInt(0, 0x7f454c46);
        bytes.put(4, (byte) 2);
        bytes.put(5, (byte) 1);
        bytes.put(6, (byte) 1);
        bytes.order(ByteOrder.LITTLE_ENDIAN);
        bytes.putShort(16, (short) 2);
        bytes.putInt(20, 1);
        bytes.putLong(32, headerSize);
        bytes.putShort(52, (short) headerSize);
        bytes.putShort(54, (short) programSize);
        bytes.putShort(56, (short) 2);
        bytes.putInt(headerSize, 1);
        bytes.putInt(headerSize + 4, 1);
        bytes.putInt(headerSize + programSize, secondProgramType);
        return Files.write(tempDir.resolve(name), bytes.array());
    }
}
