package com.morescript.tools.shared;

import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptIDE;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * 将最近一次体素化的调试统计导出为 Markdown 报告（跟随当前游戏语言）。
 */
public final class DebugReport {

    private DebugReport() {}

    public static void export(VoxelizationHelper.Result d, String toolName, String contextLine,
            int verts, int faces) {
        try {
            // 调试报告：config/morescript/logs/（原 debug_reports/，改名以与配置数据区分）
            Path dir = FabricLoader.getInstance().getConfigDir()
                .resolve("morescript").resolve("logs");
            Files.createDirectories(dir);
            String ts = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
            Path file = dir.resolve("morescript-debug-" + ts + ".md");
            Files.writeString(file, buildMarkdown(d, toolName, contextLine, verts, faces));
            MoreScriptIDE.addOutput(I18n.get("tool.common.exported", file));
            var player = Minecraft.getInstance().player;
            if (player != null) {
                player.sendSystemMessage(Component.literal(I18n.get("tool.common.exported", file)));
            }
        } catch (Exception e) {
            MoreScriptIDE.addOutput(I18n.get("tool.common.export_failed", e.getMessage()));
        }
    }

    private static String buildMarkdown(VoxelizationHelper.Result d, String toolName,
            String contextLine, int verts, int faces) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(I18n.get("debug_report.title")).append('\n');
        sb.append("- ").append(I18n.get("debug_report.time")).append(": ")
            .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())).append('\n');
        sb.append("- ").append(I18n.get("tool.run.name")).append(": ").append(toolName).append('\n');
        sb.append("- ").append(I18n.get("debug_report.version")).append(": ")
            .append(modVersion("morescript")).append(" | Axiom ").append(modVersion("axiom"))
            .append(" | MC ").append(modVersion("minecraft"))
            .append(" | Java ").append(System.getProperty("java.version")).append('\n');
        sb.append('\n');

        // 体素化统计
        sb.append("## ").append(I18n.get("debug_report.section_stats")).append('\n');
        sb.append("| ").append(I18n.get("debug_report.metric")).append(" | ")
            .append(I18n.get("debug_report.value")).append(" |\n|---|---|\n");
        row(sb, "tool.common.candidates", "%,d", d.debugCandidate);
        row(sb, "tool.common.interior", "%,d", d.debugInterior);
        row(sb, "tool.common.edge", "%,d", d.debugEdge);
        row(sb, "tool.common.air", "%,d", d.debugAir);
        row(sb, "tool.common.hit", "%,d", d.debugHit);
        if (d.debugCandidate > 0) {
            sb.append("| ").append(I18n.get("debug_report.fill_rate")).append(" | ")
                .append(String.format("%.1f%%", 100.0 * d.debugHit / d.debugCandidate)).append(" |\n");
        }
        row(sb, "tool.common.region", "%dx%dx%d", d.debugBoundsX, d.debugBoundsY, d.debugBoundsZ);
        sb.append('\n');

        // 类型分布
        sb.append("## ").append(I18n.get("debug_report.section_types")).append('\n');
        sb.append("| ").append(I18n.get("debug_report.metric")).append(" | ")
            .append(I18n.get("debug_report.value")).append(" |\n|---|---|\n");
        if (d.debugTypeCounts != null) {
            int[] c = d.debugTypeCounts;
            for (VoxelBlockStates.CategoryRange cat : VoxelBlockStates.CATEGORIES) {
                typeRow(sb, c, cat.from(), cat.to(), cat.i18nKey());
            }
        }
        row(sb, "tool.common.fill_interior", "%,d", d.debugFillInterior);
        row(sb, "tool.common.fill_near_edge", "%,d", d.debugFillNearEdge);
        sb.append('\n');

        // 耗时
        sb.append("## ").append(I18n.get("debug_report.section_timing")).append('\n');
        sb.append("| ").append(I18n.get("debug_report.stage")).append(" | ")
            .append(I18n.get("debug_report.duration")).append(" |\n|---|---|\n");
        row(sb, "tool.common.classify_ms", "%dms", d.debugPreclassMs);
        row(sb, "tool.common.match_ms", "%dms", d.debugMatchMs);
        long javaOther = d.debugJavaMs - d.debugPreclassMs - d.debugMatchMs;
        if (javaOther < 0) javaOther = 0;
        row(sb, "tool.common.java_other_ms", "%dms", javaOther);
        row(sb, "tool.common.total_ms", "%dms", d.debugPreclassMs + d.debugMatchMs);
        if (d.debugEdge > 0) {
            sb.append("| ").append(I18n.get("tool.common.per_edge_ms")).append(" | ")
                .append(String.format("%.2fms", (float) d.debugMatchMs / d.debugEdge)).append(" |\n");
        }
        sb.append('\n');

        // 并行度与裁剪
        sb.append("## ").append(I18n.get("debug_report.section_parallel")).append('\n');
        sb.append("- ").append(I18n.get("tool.common.parallel")).append(": ")
            .append(d.debugThreadCount).append(" / ").append(d.debugCoreCount).append('\n');
        if (d.debugEdge > 0) {
            sb.append("- ").append(I18n.get("tool.common.cand_mean")).append(": ")
                .append(String.format("%.1f / %.1f / %.1f",
                    d.debugCand16 / (double) d.debugEdge,
                    d.debugCand32 / (double) d.debugEdge,
                    d.debugCand64 / (double) d.debugEdge)).append('\n');
        }
        sb.append('\n');

        // 网格与工具状态
        sb.append("## ").append(I18n.get("debug_report.section_mesh")).append('\n');
        sb.append("- ").append(I18n.get("tool.common.mesh_debug", verts, faces)).append('\n');
        if (!contextLine.isEmpty()) {
            sb.append("- ").append(I18n.get("tool.common.tool_state")).append(": ").append(contextLine).append('\n');
        }
        sb.append('\n');

        // 系统信息
        sb.append("## ").append(I18n.get("debug_report.section_system")).append('\n');
        sb.append("- ").append(systemLine()).append('\n');

        return sb.toString();
    }

    private static void row(StringBuilder sb, String key, String fmt, Object... args) {
        sb.append("| ").append(I18n.get(key)).append(" | ")
            .append(String.format(fmt, args)).append(" |\n");
    }

    private static void typeRow(StringBuilder sb, int[] counts, int from, int to, String i18nKey) {
        int sum = 0;
        for (int i = from; i < to && i < counts.length; i++) sum += counts[i];
        sb.append("| ").append(I18n.get(i18nKey)).append(" | ")
            .append(String.format("%,d", sum)).append(" |\n");
    }

    private static String modVersion(String id) {
        return FabricLoader.getInstance().getModContainer(id)
            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
    }

    private static String systemLine() {
        try {
            long max = Runtime.getRuntime().maxMemory() / (1024 * 1024);
            long used = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
            String gl = org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_RENDERER);
            return String.format("Java %s | %d/%dMB | %s",
                System.getProperty("java.version"), used, max, gl);
        } catch (Throwable t) {
            return "N/A";
        }
    }
}
