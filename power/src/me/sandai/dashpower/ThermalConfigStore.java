/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import android.os.Environment;
import android.os.FileUtils;
import android.util.AtomicFile;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Per-user settings, read and committed on the thermal worker. */
final class ThermalConfigStore {
    static final class Config {
        boolean enabled = true;
        boolean performanceMode;
        final Map<String, Integer> overrides = new HashMap<>();

        Config copy() {
            Config copy = new Config();
            copy.enabled = enabled;
            copy.performanceMode = performanceMode;
            copy.overrides.putAll(overrides);
            return copy;
        }
    }

    private static AtomicFile file(int user) {
        return new AtomicFile(new File(Environment.getDataSystemDeDirectory(user),
                "dash-thermal.json"));
    }

    static Config read(int user) throws IOException, JSONException {
        AtomicFile file = file(user);
        Config config = new Config();
        if (!file.exists()) return config;
        JSONObject root = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
        if (root.getInt("version") != 1) throw new IllegalStateException("User schema");
        config.enabled = root.getBoolean("enabled");
        config.performanceMode = root.optBoolean("performanceMode", false);
        JSONObject overrides = root.getJSONObject("overrides");
        for (String pkg : overrides.keySet()) {
            int id = overrides.getInt(pkg);
            if (!ThermalProfiles.selectable(id) || id == ThermalProfiles.AUTO) {
                throw new IllegalStateException("Invalid saved profile " + id);
            }
            config.overrides.put(pkg, id);
        }
        return config;
    }

    static void write(int user, Config config) throws IOException, JSONException {
        byte[] bytes = new JSONObject()
                .put("version", 1)
                .put("enabled", config.enabled)
                .put("performanceMode", config.performanceMode)
                .put("overrides", new JSONObject(config.overrides))
                .toString().getBytes(StandardCharsets.UTF_8);
        AtomicFile file = file(user);
        FileOutputStream out = file.startWrite();
        try {
            if (FileUtils.setPermissions(out.getFD(), 0600, -1, -1) != 0) {
                throw new IOException("Cannot secure thermal settings");
            }
            out.write(bytes);
            file.finishWrite(out);
        } catch (IOException | RuntimeException e) {
            file.failWrite(out);
            throw e;
        }
        // AtomicFile logs a failed rename instead of propagating it to the caller.
        if (!Arrays.equals(bytes, file.readFully())) {
            throw new IOException("Thermal settings were not published");
        }
    }
}
