package com.morescript.tools.shared;

import com.morescript.i18n.I18n;
import com.morescript.ui.ImGuiSafe;
import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.ImGuiHelper;
import com.moulberry.axiom.editor.widgets.SelectBlockWidget;
import com.moulberry.axiom.i18n.AxiomI18n;
import imgui.moulberry92.ImGui;

/**
 * 「方块族」网格：一行 = 一个方块族，`[方块图标] [勾选框] 标签`。
 *
 * <h2>这是所有变体选择器的**唯一渲染实现**</h2>
 * 此前有两套各自手写的循环，风格始终对不齐：
 * <ul>
 *   <li>{@link BlockPalette} —— 8 个固定槽位（全块 + 7 类变体），方块不可自选。</li>
 *   <li>{@code MimicBrush} —— 20 个方块族，每族可自选基础方块；
 *       先是 190 行复制粘贴，后来改成"看起来像"却仍是自己的循环。</li>
 * </ul>
 * 现在两者都走这里。**差异只剩数据**：族的数量、标签、以及"是否可勾选"
 * （全块永远启用，没有开关）。新增族 = 往列表里加一项。
 *
 * <h2>交互（与 Axiom 调色板一致）</h2>
 * 方块图标点击 → 打开选择器；拖放图标 → 替换方块。选择器本身是 Axiom 的
 * {@link SelectBlockWidget}，弹出内容与主题由它提供，所以本组件不需要自己画。
 */
public final class VariantFamilyGrid {

    /** 方块状态的读写。 */
    public interface Stater {
        CustomBlockState get();
        void set(CustomBlockState s);
    }

    /**
     * 开关的读写。
     *
     * @param index 该族在 {@code toggles} 数组中的下标（-1 表示不适用）
     */
    public interface Toggler {
        boolean get(boolean[] toggles, int index);
        void set(boolean[] toggles, int index, boolean on);
    }

    /**
     * 由两个 lambda 组装 {@link Stater}。
     *
     * <p>必须这样包装：{@code Stater} 有 get/set 两个方法，**不是函数式接口**，
     * 所以写不出 `s -> field = s` 这样的单个 lambda。有了这个工厂，族定义可以一行写完。
     */
    public static Stater stater(java.util.function.Supplier<CustomBlockState> getter,
                                java.util.function.Consumer<CustomBlockState> setter) {
        return new Stater() {
            @Override public CustomBlockState get() { return getter.get(); }
            @Override public void set(CustomBlockState s) { setter.accept(s); }
        };
    }

    /** 由两个 lambda 组装 {@link Toggler}（读/写各自字段，与下标无关）。 */
    public static Toggler toggler(java.util.function.BooleanSupplier getter,
                                  java.util.function.Consumer<Boolean> setter) {
        return new Toggler() {
            @Override public boolean get(boolean[] toggles, int index) { return getter.getAsBoolean(); }
            @Override public void set(boolean[] toggles, int index, boolean on) { setter.accept(on); }
        };
    }

    /**
     * 一个方块族。
     *
     * @param i18nKey      标签的 i18n key
     * @param pickerId     控件 id（同一界面内必须唯一）
     * @param defaultState 首次使用时的默认方块（返回 {@code null} 时该族会被跳过）
     * @param picker       选择器实例
     * @param stater       方块读写
     * @param toggle       开关读写（无开关的族为 {@code null}）
     * @param hasToggle    是否有勾选框（全块为 {@code false}）
     */
    public record Family(String i18nKey, int pickerId, java.util.function.Supplier<CustomBlockState> defaultState,
                         SelectBlockWidget picker, Stater stater, Toggler toggle, boolean hasToggle) {

        /** 带开关的族。 */
        public static Family of(String i18nKey, int pickerId,
                                java.util.function.Supplier<CustomBlockState> defaultState,
                                SelectBlockWidget picker, Stater stater, Toggler toggle) {
            return new Family(i18nKey, pickerId, defaultState, picker, stater, toggle, true);
        }

        /** 无开关的族（全块：永远启用）。 */
        public static Family alwaysOn(String i18nKey, int pickerId,
                                      java.util.function.Supplier<CustomBlockState> defaultState,
                                      SelectBlockWidget picker, Stater stater) {
            return new Family(i18nKey, pickerId, defaultState, picker, stater, null, false);
        }
    }

    private final Family[] families;

    public VariantFamilyGrid(Family[] families) {
        if (families == null || families.length == 0) {
            throw new IllegalArgumentException("VariantFamilyGrid 至少需要一个族");
        }
        this.families = families.clone();
    }

    public Family[] families() {
        return families.clone();
    }

    public int size() {
        return families.length;
    }

    public Family family(int index) {
        return families[index];
    }

    /**
     * 渲染全部族（顺序 = 数组顺序）。
     *
     * @param toggles 开关数组（可为 {@code null}）；各族按自己的下标读取
     */
    public void render(boolean[] toggles) {
        for (int idx = 0; idx < families.length; idx++) {
            Family f = families[idx];

            CustomBlockState cur = f.stater().get();
            if (cur == null) {
                cur = f.defaultState() == null ? null : f.defaultState().get();
                if (cur == null) {
                    // 没有可用默认值：跳过而不是把 null 交给控件（那会崩）
                    continue;
                }
                f.stater().set(cur);
            }

            int id = f.pickerId();

            // ★ 每个族必须有自己的 ImGui ID 作用域。
            //
            // 原因：{@code ImGuiHelper.blockStateButton(state, id, size)} 里的 int `id`
            // **不参与 ImGui 的 ID 计算** —— 它内部是用**方块标识符**造 ID 的
            // （javap 可见：getCustomBlock() → getIdentifier() → toString() → 拼进 ID）。
            // 于是两个族只要用了同一个方块，它们的按钮（以及紧随其后的勾选框、标签）
            // 就共享同一个 ImGui ID —— 点一个会串到另一个、勾选状态互相覆盖，
            // 表现为"开关关不掉""方块选择不生效"。
            // 用 pushID/popID 把每个族包起来，才是隔离交互的正确做法。
            ImGui.pushID("variantFamily");
            ImGui.pushID(id);
            try {
                renderRow(f, cur, id, toggles, idx);
            } finally {
                ImGui.popID();
                ImGui.popID();
            }
        }
    }

    /** 渲染一族一行（调用方已为该族压好 ImGui ID 作用域）。 */
    private void renderRow(Family f, CustomBlockState cur, int id, boolean[] toggles, int idx) {
        // 1) 方块图标：点击打开选择器 / 拖放替换
        if (ImGuiHelper.blockStateButton(cur, ("##familyBtn" + id).hashCode(),
                (int) (32.0f * EditorUI.getUiScale()))) {
            f.picker().open();
        }
        CustomBlockState dropped = ImGuiHelper.blockStateDragDrop(cur);
        if (dropped != null) {
            f.stater().set(dropped);
            cur = dropped;
        }

        // 2) 勾选框（仅在有开关的族上；全块没有）
        if (f.hasToggle() && f.toggle() != null) {
            boolean v = f.toggle().get(toggles, idx);
            ImGui.sameLine();
            if (ImGui.checkbox("##familyToggle", v)) {
                f.toggle().set(toggles, idx, !v);
            }
        }

        // 3) 标签
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get(f.i18nKey()));

        // 4) 选择器结果 + 弹窗
        CustomBlockState result = f.picker().getResultState();
        if (result != null && result != cur) {
            f.stater().set(result);
        }
        f.picker().render(AxiomI18n.get("axiom.widget.select_block"), EditorUI.getBlockList());

        // 5) 一族一行：不结束当前行的话，所有族会堆在同一行
        ImGui.newLine();
    }
}
