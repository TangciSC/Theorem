package com.morescript.tools.nodegraph;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;

import net.minecraft.client.Minecraft;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 节点图规则文件持久化(纯 IO: 目录/列表/保存/加载, 不触碰编辑器状态)。
 * 图状态变更(撤销/选中/脏标记)由 NodeEditorWindow 处理, 本类仅负责文件读写。
 */
public final class NodeGraphPersistence {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static List<String> ruleFilesCache;

    private NodeGraphPersistence() {}

    /**
     * 节点图的保存目录：{@code config/morescript/nodegraph/}。
     *
     * <p><b>为什么从装配目录里分出来</b>：原先这里是
     * {@code config/morescript/assemblage/rules/} —— 与**装配定义**共用同一个目录。
     * 结果是节点图编辑器"保存/另存为"的列表里会混进装配文件（`默认装配.json`），
     * 而装配的规则列表里也会出现纯节点图（`新节点图.json`），两边互相干扰、用户难以分辨。
     * 现在节点图独立成 {@code nodegraph/}，与 {@code assets/assemblage/} 平行、互不干涉。
     */
    public static Path rulesDir() {
        return Minecraft.getInstance().gameDirectory.toPath()
            .resolve("config").resolve("morescript").resolve("nodegraph");
    }

    /** 已保存规则文件名列表(缓存, 失效后重建)。 */
    public static List<String> listRules() {
        if (ruleFilesCache != null) return ruleFilesCache;
        List<String> names = new ArrayList<>();
        Path dir = rulesDir();
        try {
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    stream.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                        .sorted()
                        .forEach(p -> {
                            String n = p.getFileName().toString();
                            names.add(n.substring(0, n.length() - 5));
                        });
                }
            }
        } catch (Exception ignored) {
        }
        ruleFilesCache = names;
        return names;
    }

    /** 规则列表缓存失效(保存/加载后调用)。 */
    public static void invalidateRuleCache() {
        ruleFilesCache = null;
    }

    /**
     * 保存图到规则文件(文件名清理 + 写入)。
     *
     * @param graph 图对象(内部 name 会被更新为有效文件名)
     * @param name  图名(可含非法字符, 内部清理)
     * @return 是否保存成功
     */
    public static boolean saveToFile(RuleGraph graph, String name) {
        try {
            Path dir = rulesDir();
            Files.createDirectories(dir);
            String n = name != null ? name.trim() : "";
            if (n.isEmpty()) n = "rule";
            graph.name = n;
            String safe = n.replaceAll("[\\\\/:*?\"<>|]", "").trim();
            if (safe.isEmpty()) safe = "rule";
            Path file = dir.resolve(safe + ".json");
            // 存盘前把运行时的关键帧数据同步进图对象 —— 放在这里而不是调用方，
            // 是为了让编辑器 / AI 工具 / 蓝图导出 / 笔刷**全部**自动带上动画，
            // 不必记得在每个保存点手动同步一次（漏一处就会静默丢动画）。
            graph.anim = com.morescript.tools.nodegraph.anim.AnimationData.get().rawChannels();
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(graph, w);
            }
            invalidateRuleCache();
            return true;
        } catch (Exception e) {
            System.err.println("[MoreScript] 规则保存失败: " + e.getMessage());
            return false;
        }
    }

    /**
     * 从规则文件加载图(含 schema 版本校验)。
     *
     * @param name 规则名(不含 .json)
     * @return 图对象; 文件不存在/解析失败返回 null
     */
    public static RuleGraph loadFromFile(String name) {
        try {
            Path file = rulesDir().resolve(name + ".json");
            if (!Files.isRegularFile(file)) return null;
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                RuleGraph g = GSON.fromJson(r, RuleGraph.class);
                if (g == null) return null;
                // Gson 会把 props 中 double[]/RampStop/curves 退化为 List/Map, 先归一化恢复运行时类型
                RuleGraphProps.normalizeGraph(g);
                // schema 版本校验(旧文件 version=0 视为 v1; 高于当前版本提示不兼容)
                if (g.version > 1) {
                    System.err.println("[MoreScript] 规则文件版本过高(v" + g.version
                        + "), 当前支持 v1, 可能解析异常: " + name);
                }
                // Blender Scale 对齐迁移: 旧 perlin Scale 默认 0.1(像素域) → 新默认 5.0(归一化域);
                // 仍为 0.1 的视为旧默认值, 自动迁移(与用户手调的 0.1 无法区分, 迁移保持频率语义一致)
                if (g.nodes != null) {
                    for (RuleGraphModel.RuleNode nd : g.nodes) {
                        if ("perlin_noise".equals(nd.type)) {
                            Object sv = nd.props.get("scale_val");
                            if (sv instanceof Number num && Math.abs(num.doubleValue() - 0.1) < 1e-9) {
                                nd.props.put("scale_val", 5.0);
                            }
                        }
                    }
                }
                return g;
            }
        } catch (Exception e) {
            System.err.println("[MoreScript] 规则加载失败: " + e.getMessage());
            return null;
        }    }
}
