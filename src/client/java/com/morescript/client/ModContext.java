package com.morescript.client;

import com.morescript.tools.MimicBrush;
import com.morescript.tools.assemblage.Assemblage;
import com.morescript.tools.assemblage.AssemblageWindow;
import com.morescript.tools.nodegraph.NodeEditorWindow;
import com.morescript.ui.Icons;

/**
 * Mod 运行时上下文:持有全部有状态的工具与窗口实例。
 * mixin 挂载点(EditorUIRenderMixin 等)与工具间相互调用经此获取实例,
 * 取代原先的静态状态,使工具状态可独立实例化、可测试。
 */
public final class ModContext {

    public static final ModContext INSTANCE = new ModContext();

    public final MimicBrush mimicBrush;
    public final Assemblage assemblage;
    public final AssemblageWindow assemblageWindow;
    public final NodeEditorWindow nodeEditorWindow;
    /** 几何节点编辑器（独立新系统；构造期只建实例，不打开窗口、不做文件 IO）。 */
    public final com.morescript.tools.geonodes.ui.GeoNodeEditorWindow geoNodeEditorWindow;

    private ModContext() {
        this.mimicBrush = new MimicBrush(Icons.MIMIC_BRUSH);
        this.assemblage = new Assemblage(Icons.ASSEMBLAGE);
        this.assemblageWindow = new AssemblageWindow(this.assemblage);
        this.nodeEditorWindow = new NodeEditorWindow();
        this.geoNodeEditorWindow = new com.morescript.tools.geonodes.ui.GeoNodeEditorWindow();
    }
}
