package com.morescript.ide;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class ImportManager {

    public static class ImportEntry {
        public final String path;

        public ImportEntry(String path) {
            this.path = path;
        }

        @Override
        public String toString() {
            return path;
        }
    }

    public static List<ImportEntry> parseImports(String code) {
        List<ImportEntry> entries = new ArrayList<>();
        if (code == null || code.isEmpty()) return entries;
        for (String line : code.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("import ")) {
                String path = trimmed.substring(7).trim();
                // Strip surrounding quotes if present: "path" -> path
                if (path.startsWith("\"") && path.endsWith("\"")) {
                    path = path.substring(1, path.length() - 1);
                }
                if (!path.isEmpty()) {
                    entries.add(new ImportEntry(path));
                }
            }
        }
        return entries;
    }

    public static List<String> validateImports(List<ImportEntry> entries) {
        List<String> warnings = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Path scriptsDir = getScriptsDir();

        for (ImportEntry entry : entries) {
            String path = entry.path;

            if (path.equals("*")) {
                if (!seen.add("*")) {
                    warnings.add("Warning: duplicate import '" + path + "'");
                }
                continue;
            }

            if (!seen.add(path)) {
                warnings.add("Warning: duplicate import '" + path + "'");
                continue;
            }

            String[] parts = com.morescript.lua.LuaImportResolver.importParts(path);

            if (path.endsWith("*")) {
                String joined = com.morescript.lua.LuaImportResolver.joinPath(parts);
                Path resolved = scriptsDir.resolve(joined);

                if (Files.isDirectory(resolved)) {
                    boolean hasLua = false;
                    try (DirectoryStream<Path> stream = Files.newDirectoryStream(resolved, "*.lua")) {
                        if (stream.iterator().hasNext()) hasLua = true;
                    } catch (Exception ignored) {}
                    if (!hasLua) {
                        warnings.add("Warning: no .lua files found in '" + joined + "'");
                    }
                } else {
                    Path file = scriptsDir.resolve(joined + ".lua");
                    if (!Files.exists(file)) {
                        warnings.add("Warning: file not found '" + joined + ".lua'");
                    }
                }
                continue;
            }

            String joined = com.morescript.lua.LuaImportResolver.joinPath(parts);
            Path asFile = scriptsDir.resolve(joined + ".lua");

            if (Files.exists(asFile)) {
                continue;
            }

            if (parts.length >= 2) {
                String[] fileParts = Arrays.copyOf(parts, parts.length - 1);
                String fileJoined = com.morescript.lua.LuaImportResolver.joinPath(fileParts);
                Path file = scriptsDir.resolve(fileJoined + ".lua");

                if (Files.exists(file)) {
                    continue;
                }
            }

            warnings.add("Warning: file not found '" + path + "'");
        }
        return warnings;
    }

    public static Path getScriptsDir() {
        return com.morescript.lua.LuaImportResolver.scriptsDir();
    }
}