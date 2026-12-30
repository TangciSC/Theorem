package com.morescript.tools;

import java.util.*;
import net.minecraft.world.InteractionResult;
import java.util.regex.*;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.brush_shapes.BrushShape;
import com.morescript.ui.AxiomRenderCompat;
import com.moulberry.axiom.core_rendering.AxiomRenderPipelines;
import com.moulberry.axiom.core_rendering.AxiomRenderer;
import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.ImGuiHelper;
import com.moulberry.axiom.editor.widgets.BrushWidget;
import com.moulberry.axiom.editor.widgets.SelectBlockWidget;
import com.moulberry.axiom.mask.MaskContext;
import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.mask.MaskManager;
import com.moulberry.axiom.pather.async.AsyncToolPatherUnique;
import com.moulberry.axiom.pather.async.AsyncToolPathProvider;
import com.moulberry.axiomclientapi.funcinterfaces.TriIntConsumer;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.render.Shapes;
import com.moulberry.axiom.render.VertexConsumerProvider;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.tools.Tool;
import org.luaj.vm2.LuaValue;
import com.morescript.exec.ScriptEngine;
import com.morescript.ide.LuaOutputSink;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptIDE;

import com.morescript.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.client.Minecraft;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

public class RunTool extends AbstractVoxelTool {

    public enum Mode {
        BRUSH("tool.run.mode_brush", "tool.run.mode_brush_hint"),
        SINGLE("tool.run.mode_single", "tool.run.mode_single_hint"),
        MULTI("tool.run.mode_multi", "tool.run.mode_multi_hint");
        public final String label, hint;
        Mode(String l, String h) { label = l; hint = h; }
    }

    enum ArgType { INT, FLOAT, BOOL, BLOCKSTATE }

    static class Arg {
        final ArgType type; final String name; String rawPattern;
        int intVal, intMin, intMax; float floatVal, floatMin, floatMax;
        boolean boolVal; String blockName;
        CustomBlockState blockState; SelectBlockWidget blockPicker;
        Arg(ArgType t, String n) { type = t; name = n; }
    }

    private final BrushWidget brushWidget = new BrushWidget();
    // 控制点列表与图标字符上提到基类 AbstractVoxelTool（撤销语义统一在那里），
    // 这里不再各存一份 —— 否则本类字段会遮蔽基类字段，基类的 undoGizmos()
    // 操作的就是另一个列表，撤销永远不生效。
    private Mode mode = Mode.BRUSH;

    public RunTool(char iconChar) {
        super(iconChar);
    }
    private boolean painting;
    private AsyncToolPathProvider pathProvider;
    private ScriptEngine currentRunner;
    private boolean multiPreview;
    private int lastGizmoState;
    private ScriptEngine previewRunner;
    private String previewCachedScript;
    private LuaValue previewCompiledBody;
    private boolean ignoreMask;

    private List<Arg> args = List.of();
    private String lastRaw = "";
    private static final Pattern RE_ARG = Pattern.compile("\\$(\\w+)(?:\\(([^)]*)\\))?\\$");

    @Override public String name() { return I18n.get("tool.run.name"); }
    @Override public char iconChar() { return super.iconChar(); }
    @Override public String keybindId() { return null; }
    @Override public int defaultKeybind() { return 0; }
    @Override public EnumSet<AxiomPermission> requiredPermissions() { return EnumSet.of(AxiomPermission.TOOL); }
    @Override public void writeSettings(CompoundTag tag) { brushWidget.writeSettings(tag); }
    @Override public void loadSettings(CompoundTag tag) { brushWidget.loadSettings(tag); }

    private void parseArgs(String raw) {
        if (raw == null || raw.equals(lastRaw)) return;
        lastRaw = raw;
        ignoreMask = raw.contains("$ignoreMask$");
        var newArgs = new ArrayList<Arg>();
        for (String line : raw.split("\r?\n")) {
            var m = RE_ARG.matcher(line);
            var matches = new ArrayList<MatchResult>();
            while (m.find()) {
                String n = m.group(1);
                if (n.equals("brush") || n.equals("once") || n.equals("multi") || n.equals("ignoreMask")) continue;
                matches.add(m.toMatchResult());
            }
            for (var mr : matches) {
                String key = mr.group(1), body = mr.group(2) != null ? mr.group(2).trim() : "";
                try {
                    switch (key) {
                        case "int" -> {
                            String[] p = body.split("\\s*,\\s*", 4); if (p.length < 4) continue;
                            var a = new Arg(ArgType.INT, p[0]);
                            a.intVal = Integer.parseInt(p[1].trim()); a.intMin = Integer.parseInt(p[2].trim()); a.intMax = Integer.parseInt(p[3].trim());
                            a.rawPattern = mr.group(); newArgs.add(a);
                        }
                        case "float" -> {
                            String[] p = body.split("\\s*,\\s*", 4); if (p.length < 4) continue;
                            var a = new Arg(ArgType.FLOAT, p[0]);
                            a.floatVal = Float.parseFloat(p[1].trim()); a.floatMin = Float.parseFloat(p[2].trim()); a.floatMax = Float.parseFloat(p[3].trim());
                            a.rawPattern = mr.group(); newArgs.add(a);
                        }
                        case "boolean" -> {
                            String[] p = body.split("\\s*,\\s*", 2); if (p.length < 2) continue;
                            var a = new Arg(ArgType.BOOL, p[0]);
                            a.boolVal = Boolean.parseBoolean(p[1].trim()); a.rawPattern = mr.group(); newArgs.add(a);
                        }
                        case "blockState" -> {
                            String[] p = body.split("\\s*,\\s*", 2); if (p.length < 2) continue;
                            var a = new Arg(ArgType.BLOCKSTATE, p[0]);
                            a.blockName = p[1].trim(); a.rawPattern = mr.group(); newArgs.add(a);
                        }
                    }
                } catch (NumberFormatException ignored) {
                    MoreScriptIDE.addOutput("[" + I18n.get("tool.run.name") + "] " + I18n.get("error.prefix") + ": " + I18n.get("tool.run.invalid_value", mr.group()));
                }
            }
        }
        args = newArgs;
    }

    private String resolveScript() {
        String raw = lastRaw;
        for (var a : args) {
            String val = switch (a.type) {
                case INT -> String.valueOf(a.intVal); case FLOAT -> String.valueOf(a.floatVal);
                case BOOL -> String.valueOf(a.boolVal);
                case BLOCKSTATE -> a.blockState != null ? String.valueOf(Block.getId(a.blockState.getVanillaState())) : String.valueOf(resolveDefaultBlock(a.blockName));
            };
            raw = raw.replace(a.rawPattern, val);
        }
        raw = raw.replace("$brush$", "").replace("$once$", "").replace("$multi$", "").replace("$ignoreMask$", "");
        return raw;
    }

    private static int resolveDefaultBlock(String name) {
        var id = Identifier.tryParse("minecraft:" + name);
        if (id == null) id = Identifier.tryParse(name);
        Block block = null; if (id != null) block = BuiltInRegistries.BLOCK.getValue(id);
        if (block == null) block = Blocks.STONE;
        return Block.getId(block.defaultBlockState());
    }

    @Override
    public void displayImguiOptions() {
        String raw = MoreScriptIDE.getCurrentScriptContent();
        parseArgs(raw);

        for (var m : Mode.values()) {
            if (ImGui.radioButton(I18n.get(m.label), mode == m)) mode = m;
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get(m.hint));
            ImGui.sameLine();
        }
        ImGui.newLine();

        if (mode == Mode.BRUSH) { ImGui.separator(); brushWidget.displayImgui(); }
        if (mode == Mode.MULTI) {
            var n = gizmoList.getGizmos().size();
            ImGui.separator(); ImGuiSafe.text(I18n.get("tool.run.control_points", n));
            if (n == 0) ImGuiSafe.textDisabled(I18n.get("tool.run.hint_multi"));
            boolean v = multiPreview;
            if (ImGui.checkbox(I18n.get("tool.run.live_preview"), v)) multiPreview = !v;
        }

        if (!args.isEmpty()) {
            ImGui.separator();
            for (var a : args) {
                String label = a.name.equals("_") ? "" : a.name;
                switch (a.type) {
                    case INT -> { int[] v = {a.intVal}; ImGui.sliderInt(label, v, a.intMin, a.intMax); a.intVal = v[0]; }
                    case FLOAT -> { float[] v = {a.floatVal}; ImGui.sliderFloat(label, v, a.floatMin, a.floatMax); a.floatVal = v[0]; }
                    case BOOL -> { boolean v = a.boolVal; if (ImGui.checkbox(label, v)) a.boolVal = !v; }
                    case BLOCKSTATE -> {
                        if (a.blockPicker == null) a.blockPicker = new SelectBlockWidget(true);
                        if (a.blockState == null) {
                            // 用 getAllBlocks()（全部方块）而不是 getBlocks()（搜索结果）——
                            // 后者取决于搜索框内容，会让"按名字找方块"静默失败。
                            var bl = EditorUI.getBlockList();
                            var all = bl.getAllBlocks();
                            if (all != null && !all.isEmpty()) {
                                for (var e : all) {
                                    if (a.blockName.equals(e.location().getPath())) { a.blockState = e.state(); break; }
                                }
                                if (a.blockState == null) {
                                    for (var e : all) {
                                        if ("stone".equals(e.location().getPath())) { a.blockState = e.state(); break; }
                                    }
                                }
                            }
                        }
                        a.blockState = ImGuiHelper.blockStateWidget(a.blockPicker, a.blockState, label, a.name.hashCode() + 3000);
                    }
                }
            }
        }
    }

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        switch (mode) {
            case BRUSH -> {
                var hit = Tool.raycastBlock();
                if (painting) {
                    if (!Tool.isMouseDown(1)) { painting = false; pathProvider.finish(); if (currentRunner != null) { currentRunner.apply(); currentRunner = null; } }
                    else if (pathProvider != null) {
                        pathProvider.update();
                        if (currentRunner != null) {
                            currentRunner.getRegion().render(ctx, Vec3.ZERO, 0.6f, 0.3f);
                        }
                    }
                }
                if (hit != null) brushWidget.renderPreview(ctx, Vec3.atCenterOf(hit.getBlockPos()), 3);
            }
            case SINGLE -> {
                var hit = Tool.raycastBlock();
                if (hit != null) Tool.renderRaycastOverlay(ctx, hit);
            }
            case MULTI -> {
                gizmoList.updateGizmos(ctx); gizmoList.renderGizmos(ctx);
                drawLines(ctx);
                var hit = Tool.raycastBlock();
                if (hit != null) Tool.renderRaycastOverlay(ctx, hit);
                if (multiPreview && !gizmoList.getGizmos().isEmpty()) {
                    updateMultiPreview();
                    if (previewRunner != null) {
                        previewRunner.getRegion().render(ctx, Vec3.ZERO, 0.5f, 0.2f);
                    }
                }
            }
        }
    }

    private void drawLines(AxiomWorldRenderContext ctx) {
        var gizmos = gizmoList.getGizmos(); if (gizmos.size() < 2) return;
        var ps = ctx.poseStack(); var vcp = VertexConsumerProvider.shared();
        var buf = vcp.begin(com.mojang.renderpearl.api.pipeline.PrimitiveTopology.DEBUG_LINES, DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH);
        ps.pushPose(); ps.translate(-ctx.position().x, -ctx.position().y, -ctx.position().z); var entry = ps.last();
        for (int i = 1; i < gizmos.size(); i++) Shapes.line(buf, entry, gizmos.get(i-1).getInterpPosition(), gizmos.get(i).getInterpPosition());
        ps.popPose(); var mesh = vcp.build();
        // 两条管线各用一个槽位，避免同一个 AxiomDrawBuffer 对象被连续 upload 互相覆盖。
        // 注意：Axiom 6.1.3/6.1.5 的 upload 每次仍会 close 旧 GpuBuffer 再 createBuffer，
        // 复用的只是 AxiomDrawBuffer 对象，不是跨帧复用 GL 缓冲。
        AxiomRenderer.setShaderColour(0, 1, 0, 1);
        AxiomRenderCompat.drawBuilt(AxiomRenderCompat.SLOT_RUN_LINES,
            AxiomRenderPipelines.LINES_WITHOUT_WRITE_DEPTH, mesh);
        AxiomRenderer.setShaderColour(0, 1, 0, 0.35f);
        AxiomRenderCompat.drawBuilt(AxiomRenderCompat.SLOT_RUN_LINES_THROUGH,
            AxiomRenderPipelines.LINES_IGNORE_DEPTH, mesh);
        AxiomRenderer.setShaderColour(1, 1, 1, 1);
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        if (mode == Mode.MULTI) {
            switch (action) {
                case LEFT_MOUSE -> { if (gizmoList.leftClick()) return UserAction.ActionResult.USED_STOP; }
                case RIGHT_MOUSE -> { var hit = Tool.raycastBlock(); if (hit != null) gizmoList.addGizmo(Vec3.atCenterOf(hit.getBlockPos())); return UserAction.ActionResult.USED_STOP; }
                // UNDO/REDO/DELETE 一律「真的改动了才消费事件」：返回 false 时落到下面的
                // NOT_HANDLED，交给 Axiom 撤销世界修改。此前用 !isEmpty() 当判断依据 ——
                // 控制点还在但历史已空时会把 Ctrl+Z 吞掉，世界修改也就撤不掉。
                case UNDO -> { if (undoGizmos()) return UserAction.ActionResult.USED_STOP; }
                case REDO -> { if (redoGizmos()) return UserAction.ActionResult.USED_STOP; }
                case DELETE -> { if (deleteGizmo()) return UserAction.ActionResult.USED_STOP; }
                case ENTER -> {
                    // executeMulti() 可能什么都没做就提前 return（脚本为空 / 脚本异常），
                    // 所以只有它真的执行了才清控制点，否则控制点白丢、用户得重新点一遍。
                    if (!gizmoList.getGizmos().isEmpty() && executeMulti()) {
                        clearGizmosAndHistory();
                    }
                    return UserAction.ActionResult.USED_STOP;
                }
                default -> { return UserAction.ActionResult.NOT_HANDLED; }
            }
            return UserAction.ActionResult.NOT_HANDLED;
        }
        if (action == UserAction.RIGHT_MOUSE) {
            var hit = Tool.raycastBlock();
            if (hit == null) return UserAction.ActionResult.USED_STOP;
            switch (mode) {
                case BRUSH -> startBrushing();
                case SINGLE -> executeSingle(hit.getBlockPos());
            }
            return UserAction.ActionResult.USED_STOP;
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    private boolean checkMask(MaskContext ctx, MaskElement mask, int x, int y, int z) {
        if (ignoreMask || mask == null) return true;
        // Axiom 6.x：MaskContext 改为"有状态"——坐标用 setPosition 写入，
        // test() 只收 ctx（旧版是 reset() + test(ctx, x, y, z)）
        ctx.setPosition(x, y, z);
        return mask.test(ctx);
    }

    private void startBrushing() {
        String script = resolveScript(); if (script.isBlank()) return;
        var runner = new ScriptEngine((LuaOutputSink) MoreScriptIDE::addOutput);
        var parts = runner.splitOnce(script); runner.clearStaged();
        boolean hasOnce = parts[1] != null;
        if (hasOnce && !parts[0].isBlank()) { try { runner.run(parts[0]); } catch (Exception e) { MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + e.getMessage()); return; } }
        String body = hasOnce ? parts[1] : parts[0];
        var compiledBody = runner.compile(body);
        currentRunner = runner; BrushShape shape = brushWidget.getBrushShape();
        var maskCtx = ignoreMask ? null : new MaskContext(Minecraft.getInstance().level);
        var mask = ignoreMask ? null : MaskManager.getDestMask();
        pathProvider = new AsyncToolPathProvider(new AsyncToolPatherUnique(shape, (TriIntConsumer) (x, y, z) -> {
            if (!checkMask(maskCtx, mask, x, y, z)) return;
            runner.setPos(x, y, z);
            try { var result = runner.runCompiled(compiledBody); if (result != null && !result.isnil() && result.isint()) runner.stageBlock(x, y, z, result.toint()); }
            catch (Exception e) { MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + e.getMessage()); }
        }));
        painting = true;
    }

    private void executeSingle(BlockPos pos) {
        if (!ignoreMask) {
            var ctx = new MaskContext(Minecraft.getInstance().level);
            var mask = MaskManager.getDestMask();
            if (!checkMask(ctx, mask, pos.getX(), pos.getY(), pos.getZ())) return;
        }
        String script = resolveScript(); if (script.isBlank()) return;
        var runner = new ScriptEngine((LuaOutputSink) MoreScriptIDE::addOutput);
        runner.setPos(pos.getX(), pos.getY(), pos.getZ()); runner.setIndex(0);
        try { var result = runner.run(script); if (result != null && !result.isnil() && result.isint()) runner.stageBlock(pos.getX(), pos.getY(), pos.getZ(), result.toint()); }
        catch (Exception e) { MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + e.getMessage()); return; }
        runner.apply();
    }

    /**
     * 执行 MULTI 模式脚本。
     *
     * @return 是否真的执行并提交了修改；{@code false} 表示脚本为空、准备阶段或运行阶段
     *         出错提前返回，调用方**不应**把它当成一次成功的执行去清空控制点。
     */
    private boolean executeMulti() {
        String script = resolveScript(); if (script.isBlank()) return false;
        var runner = new ScriptEngine((LuaOutputSink) MoreScriptIDE::addOutput);
        var parts = runner.splitOnce(script); runner.clearStaged();
        boolean hasOnce = parts[1] != null;
        if (hasOnce && !parts[0].isBlank()) { try { runner.run(parts[0]); } catch (Exception e) { MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + e.getMessage()); return false; } }
        String body = hasOnce ? parts[1] : parts[0];
        var compiledBody = runner.compile(body);
        var gizmos = gizmoList.getGizmos();
        var positions = new ArrayList<Vec3>();
        for (var g : gizmos) positions.add(g.getInterpPosition());
        runner.setGizmoPositions(positions);
        var maskCtx = ignoreMask ? null : new MaskContext(Minecraft.getInstance().level);
        var mask = ignoreMask ? null : MaskManager.getDestMask();
        int idx = 0;
        for (var g : gizmos) {
            var v = g.getInterpPosition();
            int ix = (int)Math.floor(v.x), iy = (int)Math.floor(v.y), iz = (int)Math.floor(v.z);
            if (!checkMask(maskCtx, mask, ix, iy, iz)) continue;
            runner.setPos(ix, iy, iz); runner.setIndex(idx++);
            try { var result = runner.runCompiled(compiledBody); if (result != null && !result.isnil() && result.isint()) runner.stageBlock(ix, iy, iz, result.toint()); }
            catch (Exception e) { MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + e.getMessage()); return false; }
        }
        // 挂上附加撤销操作：Ctrl+Z 撤销这批方块时一并还原控制点。
        // （脚本通道原先没有透传口 —— 见 ScriptStagingRegion.apply(String, AdditionalUndoOperation)）
        runner.apply(new RunToolUndoOp());
        MoreScriptIDE.addOutput(I18n.get("tool.run.executed_count", gizmos.size()));
        // 控制点的清空交给调用方（只有真的执行成功才清）：这里不再无条件清，也不用 while(undo)
        // —— 那会留下脏 redo 记录并把历史指针停在栈底。
        return true;
    }

    private void updateMultiPreview() {
        int hash = gizmoHash();
        if (hash == lastGizmoState && previewRunner != null) return;
        lastGizmoState = hash;

        String script = resolveScript();
        if (script.isBlank()) { previewRunner = null; previewCachedScript = null; return; }

        boolean scriptChanged = !script.equals(previewCachedScript);
        if (scriptChanged) {
            previewCachedScript = script;
            previewRunner = new ScriptEngine((LuaOutputSink) MoreScriptIDE::addOutput);
            var parts = previewRunner.splitOnce(script);
            boolean hasOnce = parts[1] != null;
            if (hasOnce && !parts[0].isBlank()) {
                try { previewRunner.run(parts[0]); } catch (Exception ignored) {}
            }
            String body = hasOnce ? parts[1] : parts[0];
            previewCompiledBody = previewRunner.compile(body);
        }

        previewRunner.clearStaged();
        var gizmos = gizmoList.getGizmos();
        var positions = new ArrayList<Vec3>();
        for (var g : gizmos) positions.add(g.getInterpPosition());
        previewRunner.setGizmoPositions(positions);
        var maskCtx = ignoreMask ? null : new MaskContext(Minecraft.getInstance().level);
        var mask = ignoreMask ? null : MaskManager.getDestMask();
        int idx = 0;
        for (var g : gizmos) {
            var v = g.getInterpPosition();
            int ix = (int)Math.floor(v.x), iy = (int)Math.floor(v.y), iz = (int)Math.floor(v.z);
            if (!checkMask(maskCtx, mask, ix, iy, iz)) continue;
            previewRunner.setPos(ix, iy, iz); previewRunner.setIndex(idx++);
            try { var result = previewRunner.runCompiled(previewCompiledBody); if (result != null && !result.isnil() && result.isint()) { previewRunner.stageBlock(ix, iy, iz, result.toint()); } }
            catch (Exception ignored) {}
        }
    }

    private int gizmoHash() {
        int h = lastRaw.hashCode();
        for (var g : gizmoList.getGizmos()) {
            var v = g.getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float)v.x);
            h = 31 * h + Float.floatToIntBits((float)v.y);
            h = 31 * h + Float.floatToIntBits((float)v.z);
        }
        for (var a : args) {
            h = 31 * h + switch (a.type) {
                case INT -> a.intVal; case FLOAT -> Float.floatToIntBits(a.floatVal);
                case BOOL -> a.boolVal ? 1 : 0; case BLOCKSTATE -> a.blockName.hashCode();
            };
        }
        return h;
    }

    @Override public void reset() { painting = false; pathProvider = null; currentRunner = null; multiPreview = false; previewRunner = null; previewCachedScript = null; }

    /**
     * 撤销世界修改时还原多点批量执行（MULTI）的控制点。
     *
     * <p>控制点的快照与重建由基类 {@link GizmoSnapshotUndoOp} 统一处理；RunTool 没有
     * 控制点以外的状态要回滚，所以这里是空体 —— 与 ImportTool 同款。
     *
     * <p>预览缓存 {@code lastGizmoState} 不必在这里手动作废：它的哈希包含全部控制点坐标，
     * 控制点一变哈希就变，下一帧自会重算。
     */
    private class RunToolUndoOp extends GizmoSnapshotUndoOp {
    }
}
