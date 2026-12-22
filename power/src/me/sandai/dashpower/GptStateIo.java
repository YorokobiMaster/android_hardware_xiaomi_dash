/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import android.os.FileUtils;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Exact-node access and a same-boot recovery journal for the vendor's non-restoring unset. */
final class GptStateIo {
    private static final Path NODE = Path.of("/sys/kernel/thermal/gpt");
    private static final Path BOOT_ID = Path.of("/proc/sys/kernel/random/boot_id");
    private final Path journal;

    GptStateIo(Path journal) {
        this.journal = journal;
    }

    String load() throws IOException {
        if (!Files.exists(journal)) return null;
        String text = Files.readString(journal);
        if (text.isEmpty()) return null;
        String[] record = text.split("\n", 2);
        if (record.length != 2) throw new IOException("Invalid GPT recovery record");
        if (!record[0].equals(Files.readString(BOOT_ID).trim())) {
            clear(); // A new kernel boot supplies its own baseline, not the prior boot's values.
            return null;
        }
        parse(record[1]);
        return record[1];
    }

    String capture() throws IOException {
        String value = Files.readString(NODE).trim();
        parse(value);
        return value;
    }

    void save(String value) throws IOException {
        // Only system_server restarts need recovery. A reboot supplies new thresholds.
        Path pending = journal.resolveSibling(journal.getFileName() + ".new");
        byte[] bytes = (Files.readString(BOOT_ID).trim() + "\n" + value)
                .getBytes(StandardCharsets.UTF_8);
        try {
            try (FileOutputStream out = new FileOutputStream(pending.toFile())) {
                if (FileUtils.setPermissions(out.getFD(), 0600, -1, -1) != 0) {
                    throw new IOException("Cannot secure GPT recovery journal");
                }
                out.write(bytes);
            }
            Files.move(pending, journal, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(pending);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    void restore(String value) throws IOException {
        int[] saved = parse(value);
        write("enable");
        write("gpt 1 " + saved[0] + " " + saved[1]);
        write("gpt 2 " + saved[2] + " " + saved[3]);
        int[] restored = parse(Files.readString(NODE).trim());
        if (restored[0] != saved[0] || restored[2] != saved[2]) {
            throw new IOException("GPT threshold restoration unconfirmed");
        }
    }

    void clear() throws IOException {
        Files.deleteIfExists(journal);
        Files.deleteIfExists(journal.resolveSibling(journal.getFileName() + ".new"));
    }

    private static int[] parse(String value) throws IOException {
        String[] fields = value.split(",", -1);
        if (fields.length != 5) throw new IOException("Invalid GPT state");
        int[] result = new int[5];
        try {
            for (int i = 0; i < result.length; i++) result[i] = Integer.parseInt(fields[i]);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid GPT state", e);
        }
        // Observed during GPU startup; OPP fields may retain this value at idle.
        if (result[0] == 666666666 || result[2] == 666666666) {
            throw new IOException("GPT thresholds unavailable");
        }
        if (result[4] == 0) throw new IOException("GPT already disabled by another owner");
        return result;
    }

    private void write(String value) throws IOException {
        try (FileOutputStream out = new FileOutputStream(NODE.toFile())) {
            out.write((value + "\n").getBytes(StandardCharsets.US_ASCII));
        }
    }
}
