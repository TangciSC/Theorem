package com.morescript.tools;

import com.morescript.tools.assemblage.Assemblage;
import com.morescript.ui.Icons;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.ToolManager;

/**
 * 工具注册表:统一注册全部 MoreScript 工具到 Axiom ToolManager。
 * 新工具只需在此追加一行,入口类不再感知具体工具类。
 */
public final class ToolRegistry {

    public static void registerAll() {
        try {
            add(new RunTool(Icons.RUN), "RunTool");
            add(new ModellingTool(Icons.MODELLING), "ModellingTool");
            add(new ShapeTool(Icons.SHAPE), "ShapeTool");
            add(new ImportTool(Icons.IMPORT), "ImportTool");
            add(new LineTool(Icons.LINE), "LineTool");
            add(new AetherFlowTool(Icons.AETHER_FLOW), "AetherFlowTool");
            add(com.morescript.client.ModContext.INSTANCE.mimicBrush, "MimicBrush");
            add(com.morescript.client.ModContext.INSTANCE.assemblage, "Assemblage");
            add(new Patina(Icons.PATINA), "Patina");
        } catch (Throwable t) {
            System.err.println("[MoreScript] Failed to register tools: " + t.getMessage());
        }
    }

    private static void add(Tool tool, String name) {
        ToolManager.addTool(tool);
        System.out.println("[MoreScript] Registered " + name);
    }

    private ToolRegistry() {}
}
