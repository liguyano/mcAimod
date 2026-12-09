package com.liguyano.mcaimod.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.neoforged.fml.loading.FMLPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Persistent owner-selected safe location, scoped by Minecraft dimension. */
final class KurumiSafeLocationStore {
    record Location(String dimension, int x, int y, int z) {}

    static Location load() {
        Path file = path();
        if (Files.notExists(file)) return null;
        try {
            JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            String dimension = json.get("dimension").getAsString();
            int x = json.get("x").getAsInt();
            int y = json.get("y").getAsInt();
            int z = json.get("z").getAsInt();
            if (dimension.isBlank() || y < -64 || y > 320
                    || Math.abs((long)x) > 30_000_000L || Math.abs((long)z) > 30_000_000L) return null;
            return new Location(dimension, x, y, z);
        } catch (RuntimeException | IOException ex) {
            KurumiWebMonitor.log("安全地点读取失败：" + ex.getMessage());
            return null;
        }
    }

    static boolean save(Location location) {
        Path file = path();
        try {
            Files.createDirectories(file.getParent());
            JsonObject json = new JsonObject();
            json.addProperty("dimension", location.dimension());
            json.addProperty("x", location.x());
            json.addProperty("y", location.y());
            json.addProperty("z", location.z());
            Path pending = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(pending, json.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(pending, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                Files.move(pending, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            KurumiWebMonitor.log("安全地点保存失败：" + ex.getMessage());
            return false;
        }
    }

    static boolean clear() {
        try { return Files.deleteIfExists(path()) || Files.notExists(path()); }
        catch (IOException ex) {
            KurumiWebMonitor.log("安全地点删除失败：" + ex.getMessage());
            return false;
        }
    }

    private static Path path() {
        return FMLPaths.CONFIGDIR.get().resolve("mcaimod-safe-location.json");
    }

    private KurumiSafeLocationStore() {}
}
