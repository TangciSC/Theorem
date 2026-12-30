package com.morescript.lua;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * Lua import 路径解析统一入口:运行时加载(LuaBootstrapper)与 IDE 校验(ImportManager)
 * 共用同一套路径语义(点号分隔 → 斜杠路径、尾部 * 通配)。
 */
public final class LuaImportResolver {

    /** 脚本根目录:config/morescript/scripts。 */
    public static Path scriptsDir() {
        return Paths.get("config", "morescript", "scripts").toAbsolutePath();
    }

    /**
     * 拆分 import 路径为路径段;尾部 "*" 视为通配段,不参与文件路径。
     * 例: "a.b.*" → ["a","b"]; "a.b" → ["a","b"]。
     */
    public static String[] importParts(String path) {
        String[] parts = path.split("\\.");
        if (parts.length > 0 && parts[parts.length - 1].equals("*")) {
            parts = Arrays.copyOf(parts, parts.length - 1);
        }
        return parts;
    }

    /** 路径段拼接为斜杠相对路径: ["a","b"] → "a/b"。 */
    public static String joinPath(String[] parts) {
        return String.join("/", parts);
    }

    private LuaImportResolver() {}
}
