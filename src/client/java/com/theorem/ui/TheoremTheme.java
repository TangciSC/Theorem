package com.theorem.ui;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImGuiStyle;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiStyleVar;

/**
 * Theorem 视觉基座：高对比「专业 DCC」主题（紧凑深灰 + 单一橙色强调）。
 *
 * <h2>为什么需要它</h2>
 * <p>在本次改动之前，Theorem 全项目**没有任何全局主题设置**，外观完全继承宿主
 * Axiom 的 ImGui 样式，于是看起来就是「ImGui 原生界面」；同时各窗口里散落着约 15 处
 * 硬编码 {@code pushStyleColor(0.16f, 0.20f, 0.24f, 1.0f)} 之类的色值，
 * 彼此不成体系（同一个"面板底色"在不同文件里是 0.07/0.08 两种值）。
 * 本类把颜色与度量集中成一份**可核对的清单**，其余 UI 代码只引用语义令牌。
 *
 * <h2>风格取向：Blender / Houdini 式 DCC</h2>
 * <p>目标观感是「紧凑的深灰工作台 + 单一暖橙强调」，而不是霓虹发光或毛玻璃卡片。
 * 由此派生三条**必须遵守**的用色纪律（违反任何一条都会立刻退回"花哨的 ImGui"）：
 * <ol>
 *   <li><b>橙色是稀缺资源</b>：只用于「当前活动 / 选中 / 键盘焦点 / 未保存标记 / 拖拽目标」。
 *       普通按钮、表头、滚动条一律中性灰 —— 参见 {@link #ACCENT}。</li>
 *   <li><b>圆角要小</b>：DCC 工具用 2~4px 的小圆角（不是 10px 药丸），
 *       窗口/子面板更小；大圆角会让界面立刻变成"移动端卡片风"。</li>
 *   <li><b>靠层级而不是靠描边</b>：深浅三层（凹陷 → 面板 → 悬浮）已经足够区分，
 *       边框只用极低对比的 1px 线，不要给每个控件都描边。</li>
 * </ol>
 *
 * <h2>⚠️ 与宿主 Axiom 的边界（关键约束）</h2>
 * <p>Theorem 运行在 **Axiom 的 ImGui 帧内**（{@code EditorUIRenderMixin} 注入
 * {@code EditorUI.drawOverlayInternal}，在第二次 {@code ImGui.render()} 之前），
 * 因此这里**不能**无条件改写全局样式属性 —— 那会连带改掉 Axiom 自己的界面。
 * 故本类区分两种用法：
 * <ul>
 *   <li>{@link #pushScoped()} / {@link #popScoped()}：只把**度量与层级色**压进 ImGui 样式栈，
 *       包围 Theorem 自己窗口的渲染区间。栈式覆盖是"按需叠加"而非拷贝整份样式，
 *       每帧几十次的成本可以忽略。这是 IDE / 各工具窗口的**默认**用法。</li>
 *   <li>{@link #applyGlobal()}：整份主题（含全部 62 个 {@code ImGuiCol}）直接写进全局样式。
 *       只在「用户显式把 Theorem 主题设为全局」时调用一次，不要每帧调用。</li>
 * </ul>
 *
 * <h2>⚠️ 原生绑定陷阱（实测确认，勿踩）</h2>
 * <ol>
 *   <li>{@code ImGuiStyle.getColor(int)} 返回的是**拷贝**。反汇编
 *       {@code imgui.moulberry92.ImGuiStyle} 可见其实现为
 *       {@code new ImVec4()} → {@code getColor(int, ImVec4)}（JNI 填充）→ 返回该实例，
 *       底层没有句柄，**改这个返回值不会写回原生样式**。
 *       所以设置颜色必须走 {@code style.setColor(...)}（本类 {@link #setCol} 已统一走这条路径）。</li>
 *   <li>颜色打包格式是 {@code IM_COL32} = {@code 0xAABBGGRR}（**红在最低字节**），
 *       与 {@code 0xRRGGBB} 的直觉顺序相反；直接塞 {@code 0xE87D0D} 会得到蓝色。
 *       本类一律用 {@code 0xRRGGBB} 字面量 + {@link #rgb(int, float)} 显式拆字节，避免手写打包。</li>
 *   <li>{@code pushStyleColor} / {@code pushStyleVar} 必须与数量相等的
 *       {@code popStyleColor(n)} / {@code popStyleVar(n)} 配对，且只能在
 *       {@code newFrame()} 之后调用（本类的调用点满足该条件）。数量不配对会污染后续窗口 ——
 *       {@link #pushScoped()} 因此带运行时计数自检（见 {@link #checkCount}）。</li>
 *   <li>{@code ImGuiStyle} 上**没有** {@code setTabBarBorderSize} /
 *       {@code setTabBarOverlineSize}，尽管 {@code ImGuiStyleVar} 里有同名枚举。
 *       要设这两项只能 {@code pushStyleVar}（实测 javap 确认）。</li>
 * </ol>
 *
 * <h2>色值</h2>
 * <p>色板取自公开发布的 Blender 4.x Dark 主题族（背景层 {@code #1D1D1D}、
 * 面板层 {@code #303030}、强调橙 {@code #E87D0D}/{@code #FFAF29}），
 * 按 ImGui 控件模型重排层级。详见 {@link #hex(int)} 与各常量注释。
 *
 * <h2>ImGui 独有控件的视觉规则（Blender 没有对应物时怎么办）</h2>
 *
 * <p>Blender 的控件集与 ImGui 并不重合。对 ImGui 独有的控件，本主题不另立风格，
 * 而是**归入 Blender 语义上最接近的那一类**，只借它的三条语法：
 * <b>①中性灰承担一切"面"</b>、<b>②橙色只回答"我在哪/我改了没存"</b>、
 * <b>③层级靠明度差而不是描边或阴影</b>。具体对照：
 *
 * <table border="1">
 *   <caption>ImGui 独有控件 → 采用的视觉依据</caption>
 *   <tr><th>ImGui 控件</th><th>Blender 无对应物，故归入</th><th>处理</th></tr>
 *   <tr><td>TabBar / TabItem</td><td>Blender 的 tab 已有，但<b>无高亮条</b>（见
 *       {@link #W_TAB_OVERLINE}）</td><td>底色用深灰；活动标签额外给顶部橙细条 ——
 *       有意偏离 Blender，理由见 {@link #W_TAB_OVERLINE}</td></tr>
 *   <tr><td>Table / 表头 / 斑马纹</td><td>Blender 的大纲视图（outliner）列表</td>
 *       <td>表头比面板暗一档（{@code #292929}）；斑马纹用
 *       {@code outliner.row_alternate} 换算的实色</td></tr>
 *   <tr><td>CollapsingHeader</td><td>Blender 的面板 header</td>
 *       <td>复用 {@code ImGuiCol.Header} 三态（中性灰），不用橙色 ——
 *       它数量多、面积大，用橙会让整片界面发橙</td></tr>
 *   <tr><td>TreeNode + TreeLines</td><td>Blender 大纲视图的层级</td>
 *       <td>连线单独一色且压暗到 {@code #3D3D3D}；<b>不给层级缩进画底色</b>，
 *       缩进本身即层级</td></tr>
 *   <tr><td>Combo / 下拉</td><td>{@code wcol_pulldown} 与 {@code wcol_menu_back}</td>
 *       <td>下拉弹层用"更暗的暗卡片"（{@link #BG_POPUP}）+ 描边，
 *       而不是"更亮的浮层" —— 这是 Blender 的菜单语言</td></tr>
 *   <tr><td>ProgressBar</td><td>{@code wcol_numslider}（数值滑块）</td>
 *       <td>槽用 {@link #FRAME}、填充用强调橙 —— 它是"当前值"的具象化</td></tr>
 *   <tr><td>ColorEdit / ColorPicker</td><td>{@code wcol_state} + 拾色器</td>
 *       <td>等宽色块 + 1px 描边；带 alpha 的格子用棋盘底</td></tr>
 *   <tr><td>Child window</td><td>Blender 的子面板（region）</td>
 *       <td>用 {@link #BG_DEEP} 压暗一档形成"内容区"，
 *       <b>不画描边</b> —— Blender 子面板本来就不描边
 *       （{@code interface_panel.cc:1115-1118}）</td></tr>
 *   <tr><td>Docking / 停靠</td><td>Blender 的 screen area 分割</td>
 *       <td>预览用强调橙半透明（表示"即将落点"，属"我在哪"语义）</td></tr>
 *   <tr><td>NavCursor / 键盘导航</td><td>Blender 无键盘焦点环</td>
 *       <td>用强调橙 —— 同样是"当前焦点在哪"</td></tr>
 *   <tr><td>拖拽落点 DragDropTarget</td><td>Blender 拖放</td>
 *       <td>用强调橙，顺带消掉 ImGui 默认的纯黄 {@code #FFFF00}</td></tr>
 * </table>
 *
 * <p><b>一句话</b>：ImGui 独有的控件不发明新配色，只回答一个问题 ——
 * "它在 Blender 里最像谁？" 然后套用那位的规则。
 *
 * <h2>与 ThemeColors 的关系</h2>
 * <p>{@link ThemeColors} 是更早的做法：它从**当前样式**里读色，让自绘控件跟随宿主主题。
 * 那是为"跟随 Axiom 主题"设计的。本类反过来 —— 定义 Theorem 自己的色板。
 * 两者可以共存：跟随宿主的部分继续用 {@code ThemeColors}，
 * 需要 DCC 身份的部分用本类常量。**不要**在同一段绘制里混用两套色源，
 * 否则同一个控件会出现两种灰。
 */
public final class TheoremTheme {

    private TheoremTheme() {}

    // ==================== 色板：中性灰层级 ====================
    //
    // 【Blender 原值 → 本主题取值】对照表（原值出处：
    //  release/datafiles/userdef/userdef_default_theme.c，本机 blender-main 源码）
    //
    //  用途              Blender 原值                       本主题      偏离理由
    //  ------------------------------------------------------------------------------------------
    //  视口/面板底       space_view3d.back = 0x3d3d3d        #303030     浮层叠在游戏画面上，
    //  编辑器/节点底     space_text.back  = 0x232323        #1A1A1A     游戏画面明暗不均，浮层需更暗
    //  面板背景          panel_back       = 0x3d3d3d        #303030     才能保证文字对比度稳定
    //  悬浮/弹出         panel_header     = 0x3d3d3d        #3A3A3A     与面板层同源，稍提亮
    //  行斑马纹          outliner.row_alternate = 0xffffff04 #363636     ImGui 无 alpha 叠加层，
    //                                                                   改为直接给等亮度灰
    //  深凹背景          无直接对应                          #161616     取自 editor_border 的深度
    //  编辑区之间的缝    editor_border    = 0x161616        #161616     ✅ 照抄
    //  元素级描边        wcol_regular.outline = 0x3d3d3d    #3D3D3D     ✅ 照抄
    //  文本编辑器行号    space_text.line_numbers = 0x777777 #777777     ✅ 照抄
    //  面板/子面板描边   panel_outline = 0xffffff11         未采用       见 LINE/propertyBorder 说明

    /** 深凹背景：比内容层更暗一档（用于输入区、检视框等"沉下去"的部分）。 */
    public static final int BG_SUNKEN     = 0x161616;
    /** 凹陷层：编辑器/画布/列表等"内容区"。对应 Blender {@code space_text.back #232323}
     *  再压暗一档，因为本主题是叠在游戏画面上的浮层（见上方对照表）。 */
    public static final int BG_DEEP       = 0x1A1A1A;
    /** 面板层：窗口主体底色。对应 Blender {@code panel_back / space_view3d.back #3D3D3D} 的压暗版。 */
    public static final int BG_PANEL      = 0x303030;
    /** 悬浮层：弹出菜单、下拉、工具提示。
     *  <p>Blender 的 {@code wcol_menu_back.inner = 0x181818} + {@code .outline = 0x242424}：
     *  <b>菜单比主界面控件更暗</b>（它是"浮起来的暗卡片"，靠描边与投影分层，不是靠变亮）。
     *  本主题取其层级关系：#202020（比面板 #303030 暗），描边 #2A2A2A 单独给 {@link #POPUP_LINE}。 */
    public static final int BG_POPUP      = 0x202020;
    /** 弹出菜单描边：Blender {@code wcol_menu_back.outline = 0x242424} 的提亮版。 */
    public static final int POPUP_LINE    = 0x2A2A2A;
    /** 行/条纹交替色（表格、列表斑马纹）。
     *  <p>Blender 用叠加式 {@code outliner.row_alternate = 0xffffff04}（4/255 白）；
     *  ImGui 的 {@code TableRowBgAlt} 是直接替换色而非叠加，故换算成等亮度的实色。 */
    public static final int BG_ROW_ALT    = 0x363636;

    /** 元素级描边：Blender {@code wcol_regular.outline = 0x3D3D3D}（照抄）。 */
    public static final int LINE          = 0x3D3D3D;
    /** 编辑区之间的缝 / 深色分割：Blender {@code editor_border = 0x161616}（照抄）。
     *  <p><b>注意它比面板底（#303030）更暗</b>，所以只适合"两块相邻内容之间的缝"，
     *  不适合画在面板上的普通分隔线（会看不见）——后者用 {@link #LINE_MID}。 */
    public static final int LINE_SOFT     = 0x161616;
    /**
     * 普通分隔线（{@code ImGui.separator()} / 分节标题下的横线）。
     *
     * <p>取 Blender 控件描边的同族值：Blender 的{@code wcol_regular.outline = 0x3D3D3D}
     * 比面板底 {@code #303030} **亮**，所以能看见；而 {@link #LINE_SOFT} 比面板底暗，
     * 画上去等于隐形。这正是之前"分隔线看不到"的原因 —— 用了"缝"的色去画"线"。
     */
    public static final int LINE_MID      = 0x3D3D3D;

    // ==================== 色板：文本三档 ====================
    //
    // Blender 的文字层级（源码出处同上）：
    //   强调   text_hi          = 0xffffff   （几乎所有 space 都有）
    //   一级   space_text.text  = 0xe6e6e6   （编辑器/视口主文本）
    //   二级   space_outliner.text = 0xc3c3c3
    //   三级   properties/console/info .text = 0xa6a6a6
    //   更弱   space_outliner.text(紧凑模式) / line_numbers = 0x777777 / 0x838383
    //
    // 【偏离】一级文本取 #E6E6E6 照抄；二三级本主题各取亮一档
    // （Blender #C3C3C3 / #A6A6A6 → 本主题 #B4B4B4 / #8A8A8A），
    // 因为浮层叠在高饱和游戏画面上，弱文本比在纯色桌面上更难读。

    /** 强调文本（Blender {@code text_hi = 0xffffff}）：当前正在编辑的字段、要点。 */
    public static final int TEXT_HI       = 0xFFFFFF;
    /** 主文本：Blender {@code space_text.text = 0xE6E6E6}（照抄）。 */
    public static final int TEXT          = 0xE6E6E6;
    /** 二级文本：次要说明、提示。 */
    public static final int TEXT_DIM      = 0xB4B4B4;
    /** 三级文本：禁用态、占位符。Blender 对应值区间 #838383~#777777。 */
    public static final int TEXT_FAINT    = 0x8A8A8A;
    /** 行号/极弱文本：Blender {@code space_text.line_numbers = 0x777777}（照抄）。 */
    public static final int TEXT_LINE_NO  = 0x777777;

    // ==================== 色板：控件（全部中性灰） ====================

    /** 输入框/滑块底槽：比面板层更暗，读作"可输入的空槽"。 */
    public static final int FRAME         = 0x242424;
    public static final int FRAME_HOVER   = 0x2C2C2C;
    public static final int FRAME_ACTIVE  = 0x333333;

    /**
     * 普通按钮底。
     *
     * <p><b>Blender 配方</b>（{@code userdef_default_theme.c:22-31} {@code wcol_regular}）：
     * 底 {@code inner = 0x545454}、描边 {@code outline = 0x3D3D3D}（1px，同心圆角带）、
     * 文字 {@code 0xE6E6E6}、圆角 {@code 0.2 × 20px = 4px}、**平涂无渐变**。
     * 悬停由 {@code widget_color_blend_from_flags()} 做 HSL 调整（S×1.15 / L×1.2），
     * 按 #545454 换算约 {@code #666666}；按下/选中态换的是 {@code inner_sel = 0x4772B3}（蓝）。
     *
     * <p><b>本主题的取舍</b>：底色取 #4B4B4B（Blender 原值 #545454 的压暗一档，
     * 以贴合"叠在游戏画面上的浮层"这个前提），悬停/按下按 Blender 的比例关系外推。
     * <b>刻意不用橙色</b>：橙在本主题里表示"当前/选中"，若普通按钮也用橙，
     * 界面上就没有"当前"可言了。
     */
    public static final int BUTTON        = 0x4B4B4B;
    public static final int BUTTON_HOVER  = 0x5E5E5E;
    public static final int BUTTON_ACTIVE = 0x6B6B6B;

    /**
     * 表头/选中行（未激活）。
     *
     * <p>同样对齐 Blender：控件外框 {@code .outline = 0x3d3d3d}。
     * 表头用于树节点、可折叠面板、可选中行 —— 数量多、面积大，
     * 所以只比面板亮一档（#484848），既读得出"这是一行"又不会抢注意力。
     * <b>不做成橙色</b>：否则整片文件浏览器发橙，直接退化成"花哨的 ImGui"。
     */
    public static final int HEADER        = 0x484848;
    public static final int HEADER_HOVER  = 0x5A5A5A;
    public static final int HEADER_ACTIVE = 0x666666;

    /** 滚动条：几乎隐形，只在悬停时明显（紧凑界面里滚动条不该抢注意力）。 */
    /** 滚动条轨道：融进内容区底色，视觉上"不存在"直到需要它。
     *  对应 Blender {@code space_text.grid = 0x1D1D1D}（编辑器里最暗的一档）。 */
    public static final int SCROLL_BG     = 0x1D1D1D;
    /** 滚动条抓取块：Blender {@code wcol_scroll.item = 0x545454} 的中性灰。 */
    public static final int SCROLL_GRAB   = 0x545454;
    public static final int SCROLL_HOVER  = 0x666666;
    public static final int SCROLL_ACTIVE = 0x787878;

    // ==================== 色板：强调橙（稀缺资源） ====================
    // 取值直接来自工作区内 Blender 官方默认主题源文件：
    //   blender-main/release/datafiles/userdef/userdef_default_theme.c
    //   .space_view3d.select = RGBA(0xed5700ff)   ← 视口"选中物体"橙，即 Blender 标志性橙
    // 注意它比"橙色"更偏橙红（#ED5700 而非 #E87D0D 那种偏黄的橙）；
    // 这是 Blender 观感的关键，换回偏黄的橙会立刻变成"游戏 UI"味。

    /** 强调色：Blender 选中橙。仅用于活动/选中/焦点/未保存/拖拽目标。 */
    public static final int ACCENT        = 0xED5700;
    /** 悬停：同色系提亮（保持色相不漂移）。 */
    public static final int ACCENT_HOVER  = 0xFF7A2E;
    /** 按下：同色系压暗。 */
    public static final int ACCENT_ACTIVE = 0xC74800;
    /**
     * 强调色的低饱和变体，用于"选中态底纹"这类大面积场合，避免刺眼。
     * <p>同一份 Blender 主题里 {@code .inner_changed = 0xcc7529}、{@code .blend = 0xcc7529} 一带
     * 就是这个"暗调橙"区间，故取同族更深的值。
     */
    public static final int ACCENT_MUTED  = 0x6B4415;

    // ==================== 色板：Blender 的"选择蓝" ====================
    // Blender 的强调色其实是**两套**，分工严格（出处：官方默认主题文件）：
    //   界面级"选中/焦点/交互"  → 蓝  0x4772b3
    //     出处：user_interface.inner_sel / interface.match / space_properties.match /
    //           space_text.hilite(0x71a8ff) / anim.playhead
    //   视口级"选中的物体"      → 橙  0xed5700
    //     出处：space_view3d.select / space_node.select
    //
    // 【本主题的修正】早先版本把这两类混为一谈，几乎每个强调位都给了橙，
    // 结果整个界面发橙、失去层次。按 Blender 的真实分工重做：
    // **蓝承担界面交互，橙只保留给"视口对象 / 未保存"这类少量位置。**

    /** 选择蓝：界面级选中、勾选、滑块激活、分隔条悬停/拖动、焦点环、标签活动条。
     *  照抄 Blender {@code inner_sel = 0x4772b3}。 */
    public static final int SELECT_BLUE   = 0x4772B3;
    /** 选择蓝的悬停提亮。 */
    public static final int SELECT_BLUE_HI = 0x5B86C7;
    /** 文本框选底（比选择蓝淡，避免大面积高亮压住文字）。 */
    public static final int SELECT_BG     = 0x3A5A80;
    /** 输入光标。官方 {@code space_text.hilite = 0x71a8ff}。 */
    public static final int CURSOR        = 0x71A8FF;

    // ==================== 色板：语义色 ====================

    public static final int ERROR         = 0xE5484D;
    public static final int WARN          = 0xE8B23A;
    public static final int OK            = 0x5FBF6A;
    /** 链接。官方 {@code .link = 0x6fa9e6}。 */
    public static final int LINK          = 0x6FA9E6;
    /**
     * 未保存标记。
     * <p>刻意**保持黄色**而不并入强调橙：橙色在本主题里表示"当前活动/选中"，
     * 而"未保存"是"需要处理"的告警语义，两者同色会让人分不清
     * "这个标签是当前打开的"还是"这个文件还没存"。
     */
    public static final int UNSAVED       = 0xE8B23A;

    // ==================== 度量：紧凑但不挤 ====================
    // 与 TheoremIDE 现有的硬编码布局常量保持一致（工具栏 28、标签栏 28、状态栏 20），
    // 这样主题只改变"观感密度"，不会把既有自适应布局算错。

    // ==================== 圆角：Blender 归一化体系 ====================
    //
    // 为什么不直接写"像素值"：Blender 的圆角是**相对控件尺寸的归一化比例**，
    // 源码 release/datafiles/userdef/userdef_default_theme.c 里：
    //     .wcol_regular = { ... .roundness = 0.2f }      // 即 20% 的控件尺寸
    // 由 source/blender/editors/interface/interface_widgets.cc:3438 换算成像素：
    //     widget_radius_from_zoom() { return wcol->roundness * U.widget_unit * zoom; }
    //     widget_radius_from_rcti() { return wcol->roundness * BLI_rcti_size_y(rect); }
    // 默认 U.widget_unit = 20px，于是 0.2f * 20 = **4px** —— 这就是 Blender 按钮的圆角。
    //
    // ImGui 的 ImGuiStyle 圆角是**绝对像素**，且在绘制时会被夹到短边的一半
    // （与 UI_GetThemeColor 无关，见 ImDrawList 圆角矩形的实现）。
    // 两种体系等价换算即：rounding = roundness × 短边。
    // 于是这里保存 Blender 的比例，并在运行时按 ImGui 实际帧高换算 ——
    // 好处是字体/DPI 变化、或用户改 FramePadding 之后，圆角比例仍然成立，
    // 不会出现"字体变大后圆角看着变小"的漂移。

    /** 控件/按钮圆角比例。Blender {@code wcol_regular.roundness} = 0.2f。 */
    private static final float ROUNDNESS_WIDGET = 0.2f;
    /** 标签页圆角比例。标签比按钮厚，稍大一点更接近 Blender 的 tab 观感。 */
    private static final float ROUNDNESS_TAB    = 0.28f;
    /** 窗口/弹窗圆角比例。Blender {@code panel_roundness} 默认 0.4f，但那是"面板"尺度；
     *  本主题的窗口叠在游戏画面上，取 0.3 与按钮形成"大容器比小控件更圆"的层级。 */
    private static final float ROUNDNESS_WINDOW = 0.30f;
    /** 滚动条抓取块：接近胶囊但不做满圆，避免"消费级 App"观感。 */
    private static final float ROUNDNESS_SCROLL = 0.5f;

    private static final float WINDOW_PAD_X = 8f,   WINDOW_PAD_Y = 7f;
    private static final float FRAME_PAD_X  = 7f,   FRAME_PAD_Y  = 4f;
    private static final float ITEM_SPACE_X = 6f,   ITEM_SPACE_Y = 4f;
    private static final float INNER_SPACE_X = 5f,  INNER_SPACE_Y = 4f;
    private static final float CELL_PAD_X   = 5f,   CELL_PAD_Y   = 3f;

    /**
     * 按比例求圆角像素值，并夹到控件短边的一半。
     *
     * <p>夹取是必须的：ImGui 在绘制圆角矩形时会把半径夹到 {@code min(w,h)/2}，
     * 我们自己先夹一次，是为了让 {@link #roundingFrame()} 返回的值与实际画出来的
     * 一致 —— 否则"配的是 8 画的是 5"，调参时会很困惑。
     */
    private static float roundingPx(float ratio, float shortSidePx) {
        float r = ratio * shortSidePx;
        float limit = shortSidePx * 0.5f;
        return r > limit ? limit : r;
    }

    /** ImGui 的控件（frame）高度 = 2×FramePadding.y + 文字行高。圆角按它换算。 */
    private static float frameHeight() {
        return FRAME_PAD_Y * 2f + ImGui.getTextLineHeight();
    }

    private static float roundingFrame()  { return roundingPx(ROUNDNESS_WIDGET, frameHeight()); }
    private static float roundingTab()    { return roundingPx(ROUNDNESS_TAB, frameHeight()); }
    private static float roundingWindow() { return roundingPx(ROUNDNESS_WINDOW, frameHeight()); }

    // ==================== 作用域覆盖（默认用法） ====================

    /**
     * ImGui 样式栈的容量。
     *
     * <p><b>这是一条硬约束，不是风格偏好。</b>Dear ImGui 把 push 进来的 style var 存在
     * 窗口的临时数据里，且**不动态扩容**（{@code ImGuiWindowTempData} 的 style vvar 数组
     * 按「初始容量 + 余量」一次性算好）。越界时 {@code IM_ASSERT} 直接触发 ——
     * 而 Axiom 打包的 ImGui **确实带着断言**（实测：{@code "Assertion Failed"} 字符串
     * 存在于 {@code imgui/moulberry92/ImGui$1.class} 与 {@code assertion/ImAssertCallback.class}
     * 的常量池里），且 ImGui 的断言失败在本绑定下表现为**整进程终止**，
     * 不是可捕获的 Java 异常（参见 {@link ThemeColors} 里记录的同类现象）。
     *
     * <p>ImGui 文档给出的下限是 16。因此本类的规矩是：
     * <b>单次作用域最多压 {@link #SCOPED_VAR_COUNT} 个 style var，且必须 ≤ 16</b>，
     * 余量留给宿主 Axiom 自己可能压入的量。超出的量改走
     * {@link #pushWritten()} 的"直写 + 备份还原"，那条路不占样式栈。
     */
    private static final int STYLE_STACK_LIMIT = 16;

    /** {@link #pushScoped()} 压入的样式变量个数，供 {@link #popScoped()} 精确弹出。 */
    private static final int SCOPED_VAR_COUNT = 14;
    /** {@link #pushScoped()} 压入的颜色个数，供 {@link #popScoped()} 精确弹出。 */
    private static final int SCOPED_COL_COUNT = 16;

    // ---- 走"直写 + 备份还原"的那批值（不占样式栈）----
    // 这些都是"整帧全局、且在同一个窗口区间内不需要变化"的量，
    // 用 pushStyleVar 表达它们纯属浪费稀缺的栈槽。
    private static final float      W_SCROLLBAR_SIZE   = 11f;
    private static final float      W_GRAB_MIN_SIZE    = 30f;
    /**
     * 禁用态：全部颜色 alpha × 该系数。
     *
     * <p><b>与 Blender 完全同机制</b>：Blender 的禁用就是把所有颜色 alpha × 0.5
     * （{@code interface_widgets.cc:3286-3296}），色值本身不变。
     * ImGui 的 {@code DisabledAlpha} 语义相同（默认 0.6），本主题取 0.5 对齐。
     */
    private static final float      W_DISABLED_ALPHA   = 0.5f;
    private static final float      W_SCROLL_ROUNDING  = ROUNDNESS_SCROLL;  // 比例，写入时按短边换算
    private static final float      W_SEP_BORDER       = 1f;
    /**
     * 普通分隔线粗细（{@code ImGuiStyleVar.SeparatorSize}）。
     *
     * <p>ImGui 默认值很小（1.0），在带 UI 缩放的界面上几乎看不出来 —— 用户反馈
     * "分界线太细"就是这个。1.6f 在 1x 下约 2 物理像素，看得清又不像分割条。
     */
    private static final float      W_SEP_SIZE         = 1.6f;
    /** 分节标题线的粗细：与普通分隔线同量级（略粗一点体现层级）。 */
    private static final float      W_SEP_TEXT_BORDER  = 1.6f;
    private static final float      W_SEP_ALIGN_X      = 0f;
    private static final float      W_SEP_ALIGN_Y      = 0.5f;
    private static final float      W_SEP_PAD_X        = 12f;
    private static final float      W_SEP_PAD_Y        = 3f;
    private static final float      W_TITLE_ALIGN_X    = 0f;
    private static final float      W_TITLE_ALIGN_Y    = 0.5f;
    /**
     * Tab 顶部高亮条的高度。
     *
     * <p><b>这是 ImGui 独有的设计，Blender 没有对应物 —— 需要说明白。</b>
     * Blender 的活动标签页<b>没有</b>任何高亮条：实现代码存在，但
     * {@code interface_widgets.cc:5409} 的 {@code #define USE_TAB_SHADED_HIGHLIGHT}
     * 被注释掉了，注释原文是 "Disabled for now, seems incorrect and also looks nicer
     * without it IMHO ;)" —— 也就是说作者**故意**去掉了它。
     * Blender 只靠"底 #1D1D1D→#303030 + 文字 #989898→#FFFFFF"区分活动标签。
     *
     * <p>那本主题为什么还留着？因为 ImGui 的标签底色差比 Blender 小得多
     * （Tab/TabSelected 都在 #262626~#303030 一带），只靠底色读不出"哪个是当前"；
     * 而 ImGui 1.92 专门提供了 {@code ImGuiTabBarFlags.DrawSelectedOverline}
     * 与 {@code ImGuiCol.TabSelectedOverline}，本就是给这种场合用的。
     * 这是<b>有意偏离 Blender</b>：取它的辨识度，不取它的形态（细横条而非发光/粗块）。
     */
    private static final float      W_TAB_OVERLINE     = 2f;

    // 备份（首次 push 时从当前样式抓取，pop 时还原）
    private static boolean writtenCaptured;
    private static float   oldScrollbarSize, oldGrabMinSize, oldScrollRounding;
    private static float   oldSepBorder, oldSepAlignX, oldSepAlignY, oldSepPadX, oldSepPadY;
    private static float   oldTitleAlignX, oldTitleAlignY, oldDisabledAlpha;

    /** 作用域嵌套深度：正常在 0 与 1 之间，用于发现"忘了 pop 又 push"。 */
    private static int scopedDepth;

    /**
     * 把 Theorem 的观感压进 ImGui 样式栈，只影响随后的 Theorem 窗口。
     *
     * <p>覆盖内容 = 布局度量（边距/圆角/间距/边框）+ 层级与文本色。
     * 之所以连颜色一起覆盖：宿主 Axiom 的基础样式可能是浅色或用户自定义主题，
     * 若只覆盖度量，深灰层级会与浅色底冲突，出现"半深半浅"的破面。
     *
     * <p><b>调用点必须与 {@link #popScoped()} 严格配对</b>，且都在同一个 ImGui 帧内。
     * 为了不让"忘了配对"变成难以定位的宿主界面串色，{@code pushScoped} 带自检：
     * <ul>
     *   <li>样式变量数超过 {@link #STYLE_STACK_LIMIT} 直接抛异常（见 {@link #checkCount}）；</li>
     *   <li>重复 push 未 pop 也直接抛异常（见 {@link #scopedDepth}）。</li>
     * </ul>
     *
     * <p><b>为什么还要数一遍 push 次数</b>：{@code popStyleColor(n)} 的 {@code n} 是常量，
     * 而 push 散在本方法体里 —— 以后有人加一条 {@code pushCol} 却忘了改常量，
     * 运行时**不会报错**，只会把样式栈永久弄歪。故此处用 {@code n} 计数自检。
     */
    public static void pushScoped() {
        if (scopedDepth != 0) {
            throw new IllegalStateException(
                "pushScoped() 重入：上一次 pushScoped() 没有对应的 popScoped()。"
                + "样式栈已经带着 Theorem 的覆盖值，再压一层会让所有 pop 数量错位。");
        }
        scopedDepth++;

        int n = 0;

        // ---- 布局度量：留在样式栈里（这些必须随窗口区间收放）----
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, WINDOW_PAD_X, WINDOW_PAD_Y); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.FramePadding, FRAME_PAD_X, FRAME_PAD_Y); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.ItemSpacing, ITEM_SPACE_X, ITEM_SPACE_Y); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.ItemInnerSpacing, INNER_SPACE_X, INNER_SPACE_Y); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.IndentSpacing, 16f); n++;
        // 圆角：按 Blender 的归一化比例 + ImGui 当前帧高换算（见 ROUNDNESS_* 的说明）
        ImGui.pushStyleVar(ImGuiStyleVar.WindowRounding, roundingWindow()); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.ChildRounding, roundingWindow()); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.PopupRounding, roundingFrame()); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.FrameRounding, roundingFrame()); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.TabRounding, roundingTab()); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.FrameBorderSize, 1f); n++;
        // 分隔线粗细：ImGui 默认 1.0px，在高 DPI / 带缩放的界面上几乎看不见。
        // 1.6f 是"看得清但不突兀"的值 —— 再粗就变成分割条，抢结构感。
        ImGui.pushStyleVar(ImGuiStyleVar.SeparatorSize, W_SEP_SIZE); n++;
        // 分节标题线粗细：必须与普通分隔线同量级，否则"分组标题"的线比普通线还细、层级反了
        ImGui.pushStyleVar(ImGuiStyleVar.SeparatorTextBorderSize, W_SEP_TEXT_BORDER); n++;
        ImGui.pushStyleVar(ImGuiStyleVar.TabBarOverlineSize, W_TAB_OVERLINE); n++;
        checkCount(n, SCOPED_VAR_COUNT, "pushScoped(StyleVar)");
        if (n > STYLE_STACK_LIMIT) {
            throw new IllegalStateException(
                "pushScoped() 压了 " + n + " 个 style var，超过 ImGui 样式栈安全上限 "
                + STYLE_STACK_LIMIT + "（ImGui 不动态扩容，越界会触发原生断言并终止进程）。");
        }

        // ---- 其余度量：直写 + 备份（不占栈槽）----
        pushWritten();

        // ---- 层级与文本 ----
        n = 0;
        pushCol(ImGuiCol.WindowBg, BG_PANEL); n++;
        pushCol(ImGuiCol.ChildBg, BG_DEEP); n++;
        pushCol(ImGuiCol.PopupBg, BG_POPUP); n++;
        pushCol(ImGuiCol.MenuBarBg, BG_PANEL); n++;
        // 元素描边用 Blender 的 wcol_*.outline (#3D3D3D)：控件轮廓靠它读出来
        pushCol(ImGuiCol.Border, LINE); n++;
        pushCol(ImGuiCol.BorderShadow, 0x000000, 0f); n++;
        pushCol(ImGuiCol.Text, TEXT); n++;
        pushCol(ImGuiCol.TextDisabled, TEXT_FAINT); n++;
        // 分隔线：颜色用 LINE_MID（比面板底更**亮**，看得见）。
        // 早先误用了 LINE_SOFT(#161616)——那是"两块相邻内容之间的缝"，比面板底更暗，
        // 画在面板上等于隐形。颜色与粗细是两个独立问题，两个都要对。
        pushCol(ImGuiCol.Separator, LINE_MID); n++;
        pushCol(ImGuiCol.FrameBg, FRAME); n++;
        pushCol(ImGuiCol.FrameBgHovered, FRAME_HOVER); n++;
        pushCol(ImGuiCol.FrameBgActive, FRAME_ACTIVE); n++;
        pushCol(ImGuiCol.TitleBg, BG_PANEL); n++;
        pushCol(ImGuiCol.TitleBgActive, BG_DEEP); n++;
        pushCol(ImGuiCol.TitleBgCollapsed, BG_PANEL); n++;
        pushCol(ImGuiCol.ScrollbarBg, SCROLL_BG); n++;
        checkCount(n, SCOPED_COL_COUNT, "pushScoped(StyleColor)");
    }

    /**
     * 把不占样式栈的那批度量写到全局样式，首次调用时备份原值。
     *
     * <p><b>可选做法，已被 {@link #pushScoped()} 采用</b>：这些量在整个 Theorem
     * 绘制区间内不变，用"直接写 + 稍后还原"表达既省栈槽、又少 12 次 push。
     *
     * <p>副作用（要知道）：若宿主 Axiom 恰好在**同一帧的同一窗口区间内**改动这些量，
     * 本方法会覆盖它、{@link #popWritten()} 再还原成本次备份的值。
     * 实际情况是 Axiom 在 Theorem 之前渲染自己的窗口，二者不重叠，所以安全。
     */
    private static void pushWritten() {
        ImGuiStyle s = ImGui.getStyle();
        if (!writtenCaptured) {
            oldScrollbarSize  = s.getScrollbarSize();
            oldGrabMinSize    = s.getGrabMinSize();
            oldScrollRounding = s.getScrollbarRounding();
            oldSepBorder      = s.getSeparatorTextBorderSize();
            oldSepAlignX      = s.getSeparatorTextAlignX();
            oldSepAlignY      = s.getSeparatorTextAlignY();
            oldSepPadX        = s.getSeparatorTextPaddingX();
            oldSepPadY        = s.getSeparatorTextPaddingY();
            oldTitleAlignX    = s.getWindowTitleAlignX();
            oldTitleAlignY    = s.getWindowTitleAlignY();
            oldDisabledAlpha  = s.getDisabledAlpha();
            writtenCaptured = true;
        }
        s.setScrollbarSize(W_SCROLLBAR_SIZE);
        s.setGrabMinSize(W_GRAB_MIN_SIZE);
        // 滚动条/滑块圆角同样按比例换算：短边分别是滚动条宽度与 GrabMinSize
        s.setScrollbarRounding(roundingPx(W_SCROLL_ROUNDING, W_SCROLLBAR_SIZE));
        s.setGrabRounding(roundingPx(ROUNDNESS_WIDGET, W_GRAB_MIN_SIZE));
        s.setSeparatorTextBorderSize(W_SEP_BORDER);
        s.setSeparatorTextAlign(W_SEP_ALIGN_X, W_SEP_ALIGN_Y);
        s.setSeparatorTextPadding(W_SEP_PAD_X, W_SEP_PAD_Y);
        s.setWindowTitleAlign(W_TITLE_ALIGN_X, W_TITLE_ALIGN_Y);
        s.setDisabledAlpha(W_DISABLED_ALPHA);
    }

    /** 还原 {@link #pushWritten()} 写过的量。 */
    private static void popWritten() {
        if (!writtenCaptured) return;
        ImGuiStyle s = ImGui.getStyle();
        s.setScrollbarSize(oldScrollbarSize);
        s.setGrabMinSize(oldGrabMinSize);
        s.setScrollbarRounding(oldScrollRounding);
        s.setSeparatorTextBorderSize(oldSepBorder);
        s.setSeparatorTextAlign(oldSepAlignX, oldSepAlignY);
        s.setSeparatorTextPadding(oldSepPadX, oldSepPadY);
        s.setWindowTitleAlign(oldTitleAlignX, oldTitleAlignY);
        s.setDisabledAlpha(oldDisabledAlpha);
    }

    private static void checkCount(int actual, int declared, String what) {
        if (actual != declared) {
            throw new IllegalStateException(
                what + " 压栈数 " + actual + " 与常量 " + declared + " 不一致："
                + "会让 popScoped() 弹错数量并污染宿主样式栈，请同步修改常量。");
        }
    }

    /** 弹出 {@link #pushScoped()} 压入的全部样式；数量不匹配会破坏后续窗口，故集中在此。 */
    public static void popScoped() {
        popWritten();
        ImGui.popStyleColor(SCOPED_COL_COUNT);
        ImGui.popStyleVar(SCOPED_VAR_COUNT);
        scopedDepth--;
    }

    /** 当前是否处于 {@link #pushScoped()} / {@link #popScoped()} 区间内（供测试页显示状态）。 */
    public static boolean isScoped() {
        return scopedDepth != 0;
    }

    /** 本类单次作用域占用的样式栈槽数（供测试页显示，用来盯住 16 上限）。 */
    public static int styleStackSlotsUsed() {
        return SCOPED_VAR_COUNT;
    }

    /** ImGui 样式栈的安全上限（见 {@link #STYLE_STACK_LIMIT} 的说明）。 */
    public static int styleStackLimit() {
        return STYLE_STACK_LIMIT;
    }

    /** 作用域压入的颜色项数（供测试页显示与自检）。 */
    public static int scopedColorCount() {
        return SCOPED_COL_COUNT;
    }

    // ---- 期望值访问器：主题测试页用它做"实际 vs 期望"的校验基准 ----
    // 让测试页依赖这些方法而不是把数字抄一遍，这样改主题时不会出现
    // "代码改了、校验还拿旧基准比对"的假失败（或更糟：假通过）。

    public static float expectedFramePaddingX()  { return FRAME_PAD_X; }
    public static float expectedFramePaddingY()  { return FRAME_PAD_Y; }
    public static float expectedItemSpacingX()   { return ITEM_SPACE_X; }
    public static float expectedItemSpacingY()   { return ITEM_SPACE_Y; }
    public static float expectedWindowPaddingX() { return WINDOW_PAD_X; }
    public static float expectedIndentSpacing()  { return 16f; }
    /** 期望的控件圆角（按当前帧高换算后的像素值）。 */
    public static float expectedFrameRounding()  { return roundingFrame(); }
    public static float expectedWindowRounding() { return roundingWindow(); }
    /** 圆角比例来源（供界面显示"这是 Blender 的 0.2f 换算来的"）。 */
    public static float widgetRoundnessRatio()   { return ROUNDNESS_WIDGET; }

    /**
     * 给单个交互控件套"选择蓝"高亮，用于主操作按钮或当前项。
     *
     * <p>用法：{@code TheoremTheme.pushPrimaryButton(); ...button...; TheoremTheme.popPrimaryButton();}
     *
     * <p><b>为什么是蓝不是橙</b>：Blender 里按钮的激活/选中态用的是
     * {@code wcol_regular.inner_sel = 0x4772b3}（蓝），橙只出现在"视口里被选中的物体"。
     * 早先版本这里给了橙，属于把两类强调混用 —— 见 {@link #SELECT_BLUE} 的分工说明。
     */
    public static void pushPrimaryButton() {
        pushCol(ImGuiCol.Button, SELECT_BLUE);
        pushCol(ImGuiCol.ButtonHovered, SELECT_BLUE_HI);
        pushCol(ImGuiCol.ButtonActive, 0x3A5F96);
    }

    /** 与 {@link #pushPrimaryButton()} 配对。 */
    public static void popPrimaryButton() {
        ImGui.popStyleColor(3);
    }

    /**
     * 橙色强调按钮。
     *
     * <p><b>默认不要用</b>：橙在本主题里表示"视口里被选中的物体 / 未保存"这类对象级状态
     * （{@code space_view3d.select}），不是界面级强调。仅在确实要表达
     * "这是当前操作的那个对象"时才用，见 {@link #SELECT_BLUE} 的分工说明。
     */
    public static void pushAccentButton() {
        pushCol(ImGuiCol.Button, ACCENT);
        pushCol(ImGuiCol.ButtonHovered, ACCENT_HOVER);
        pushCol(ImGuiCol.ButtonActive, ACCENT_ACTIVE);
    }

    /** 与 {@link #pushAccentButton()} 配对。 */
    public static void popAccentButton() {
        ImGui.popStyleColor(3);
    }

    /** 给单个控件套"危险操作"红色（删除等）。 */
    public static void pushDangerButton() {
        pushCol(ImGuiCol.Button, ERROR);
        pushCol(ImGuiCol.ButtonHovered, 0xF0575C);
        pushCol(ImGuiCol.ButtonActive, 0xC33A3F);
    }

    /** 与 {@link #pushDangerButton()} 配对。 */
    public static void popDangerButton() {
        ImGui.popStyleColor(3);
    }

    /**
     * 单独覆盖一个样式色（用完自行 {@code popStyleColor()}）。
     *
     * <p>存在的意义是让调用点写成一行：{@code TheoremTheme.pushColor(ImGuiCol.ButtonActive, TheoremTheme.BUTTON_ACTIVE)}
     * 而不是在业务代码里摊开 {@code rgb(...)} 的四个分量 —— 后者既啰嗦又容易漏改一个分量。
     */
    public static void pushColor(int styleCol, int hexRgb) {
        pushCol(styleCol, hexRgb, 1f);
    }

    /** 单独覆盖一个样式色（带 alpha）。 */
    public static void pushColor(int styleCol, int hexRgb, float alpha) {
        pushCol(styleCol, hexRgb, alpha);
    }

    // ==================== 带动画的控件 ====================

    /** 悬停趋近速率（基准值）。约 100ms 收敛 70%，与分隔条保持一致的手感。 */
    private static final float HOVER_RATE = 14f;

    /**
     * 带悬停过渡的按钮：底色在"静止"与"悬停"之间连续插值，而不是 ImGui 原生的瞬变。
     *
     * <p><b>为什么要包一层</b>：ImGui 的三态颜色是**跳变**的 —— 鼠标进入的那一帧
     * 按钮底色直接从 {@code Button} 变成 {@code ButtonHovered}。人眼对这种跳变很敏感，
     * 这是"廉价感"的主要来源之一。这里用 {@link TheoremAnim#value} 按 key 记录一个 0..1 的
     * 悬停度并逐帧趋近，再插值成颜色，于是悬停是"亮起来"而不是"亮一下"。
     *
     * <p><b>为什么颜色用"上一帧的悬停度"</b>：立即模式里，ImGui 提交控件的那一刻才知道
     * 鼠标是否悬停，而颜色必须在提交**之前**压好。所以只能用上一帧的值 —— 视觉上滞后
     * 一帧（&lt;17ms），看不出来；提交后再用这一帧的真实悬停状态推进，供下一帧使用。
     *
     * <p>状态按 {@code key} 存在 {@link TheoremAnim} 里，调用点不必自己加字段 ——
     * 立即模式里每个动画都要一个变量，散落各处很快就会失控。
     *
     * @param id    传给 ImGui 的控件 id（建议含 {@code ##} 以免与标签冲突）
     * @param key   动画状态键，必须稳定唯一（通常用 {@code "btn." + id}）
     * @param width 宽度；传 0 表示由文字决定
     */
    public static boolean animatedButton(String id, String key, float width) {
        // 颜色用"上一帧算出的悬停度"：ImGui 提交控件那一刻才知道是否悬停，
        // 而颜色必须在提交**之前**压好。取上一次的值即可（滞后一帧 <17ms，看不出来）。
        float hover = TheoremAnim.peek(key);
        pushCol(ImGuiCol.Button, TheoremAnim.lerpColor(BUTTON, BUTTON_HOVER, hover));
        pushCol(ImGuiCol.ButtonHovered, BUTTON_HOVER);
        pushCol(ImGuiCol.ButtonActive, BUTTON_ACTIVE);
        boolean clicked = width > 0f ? ImGui.button(id, width, 0f) : ImGui.button(id);
        boolean hovered = ImGui.isItemHovered();
        ImGui.popStyleColor(3);

        // 用这一帧的真实悬停状态推进，供下一帧使用。
        // hoverOf 保证同一帧只推进一次 —— 直接调 value() 两次会让过渡跑双倍速。
        TheoremAnim.hoverOf(key, hovered, HOVER_RATE);
        return clicked;
    }

    /** {@link #animatedButton} 的等宽简写（宽度由文字决定）。 */
    public static boolean animatedButton(String id, String key) {
        return animatedButton(id, key, 0f);
    }

    // ==================== 全局应用（显式调用，勿每帧调用） ====================

    /**
     * 是否已执行过 {@link #applyGlobal()}。
     *
     * <p>用于 {@link #applyGlobalOnce()} 的幂等判断。注意 {@link #applyGlobal()} 自身
     * <b>可以重复调用</b>（幂等重放），闩锁只挡"每帧反复调"这种误用。
     */
    private static boolean globalApplied;

    /**
     * 幂等版：只在没施加过时施加。用于渲染入口的"每帧可能被调用"的场景。
     *
     * @return 本次是否真的施加了
     */
    public static boolean applyGlobalOnce() {
        if (globalApplied) return false;
        applyGlobal();
        return true;
    }

    /**
     * 把 DCC 主题写进**全局** ImGui 样式（含全部 62 个 {@code ImGuiCol} 与全部度量）。
     *
     * <p><b>⚠️ 这会改掉宿主 Axiom 的界面</b>：Theorem 与 Axiom 共用同一个 ImGui 上下文
     * （{@code EditorUIRenderMixin} 就注入在 Axiom 的 {@code drawOverlayInternal} 里），
     * 全局样式一改，Axiom 自己的窗口、菜单、工具栏会一起变色。
     *
     * <p><b>这是用户主动选择"全局模式"时才发生的事</b>，属于有意覆盖宿主主题。
     * 代价要说清楚：Axiom 自带的主题系统（{@code StyleManager} / 内置 dark·light /
     * 用户在 {@code StyleEditorWindow} 里保存的自定义主题）会被这套配色盖住 ——
     * 因为 ImGui 只有一个样式对象，两套主题不可能同时生效。
     * 想还原宿主主题请调 {@link #restoreHostTheme()}。
     *
     * <p><b>可重复调用</b>：整体覆写而非增量叠加，所以重复施加结果一致。
     * 这一点是必要的 —— 用户可能中途去 Axiom 的样式编辑器里改过东西，
     * 此时需要能重新盖一遍。
     */
    public static void applyGlobal() {
        globalApplied = true;
        ImGuiStyle s = ImGui.getStyle();

        // ---- 度量 ----
        s.setWindowPadding(WINDOW_PAD_X, WINDOW_PAD_Y);
        s.setFramePadding(FRAME_PAD_X, FRAME_PAD_Y);
        s.setItemSpacing(ITEM_SPACE_X, ITEM_SPACE_Y);
        s.setItemInnerSpacing(INNER_SPACE_X, INNER_SPACE_Y);
        s.setCellPadding(CELL_PAD_X, CELL_PAD_Y);
        s.setIndentSpacing(16f);
        s.setScrollbarSize(W_SCROLLBAR_SIZE);
        s.setGrabMinSize(W_GRAB_MIN_SIZE);
        s.setWindowRounding(roundingWindow());
        s.setChildRounding(roundingWindow());
        s.setPopupRounding(roundingFrame());
        s.setFrameRounding(roundingFrame());
        s.setGrabRounding(roundingPx(ROUNDNESS_WIDGET, W_GRAB_MIN_SIZE));
        s.setTabRounding(roundingTab());
        // Tab 底边 1px：Blender 用"比底色更暗的缝"分隔区域，标签栏与内容区之间同理
        s.setTabBorderSize(1f);
        s.setScrollbarRounding(roundingPx(W_SCROLL_ROUNDING, W_SCROLLBAR_SIZE));
        s.setWindowBorderSize(1f);
        s.setChildBorderSize(1f);
        s.setPopupBorderSize(1f);
        s.setFrameBorderSize(1f);
        s.setSeparatorTextBorderSize(1f);
        s.setSeparatorTextAlign(0f, 0.5f);
        s.setSeparatorTextPadding(12f, 3f);
        s.setWindowTitleAlign(0f, 0.5f);
        s.setButtonTextAlign(0.5f, 0.5f);
        s.setSelectableTextAlign(0f, 0.5f);
        // 注意：ImGuiStyle 里**没有** setTabBarBorderSize / setTabBarOverlineSize
        // （尽管 ImGuiStyleVar 枚举里有 TabBarBorderSize / TabBarOverlineSize）。
        // 这两个只能走 pushStyleVar，即 applyGlobal() 无法覆盖，
        // 因此 Tab 顶部橙条在"全局模式"下仍需 pushScoped() 补上。
        s.setTreeLinesSize(1f);
        s.setTreeLinesRounding(0f);
        s.setImageRounding(0f);
        s.setDisabledAlpha(0.45f);
        s.setAlpha(1f);
        s.setAntiAliasedLines(true);
        // 刻意**不开** AntiAliasedLinesUseTex：它要求后端以双线性过滤采样字体图集，
        // 在自定义后端（此处是 Axiom 的 CustomImGuiImplB3D）上拿不到保证，
        // 一旦不满足会出现线条发虚/错位。多边形的几何 AA 已经足够。
        s.setAntiAliasedLinesUseTex(false);
        s.setAntiAliasedFill(true);

        // ---- 全部 62 个颜色 ----
        // 统一走 setColor(int,int,int,int,int){@code (r,g,b,a) 以 0-255 计}。
        // 刻意不用 setColor(int,float,float,float,float)：那需要先建 float[]，
        // 而绑定里**不存在** setColor(int, float[]) 重载（实测 javap 仅有
        // (int,float,float,float,float) / (int,int,int,int,int) / (int,int) 三种），
        // 传数组会直接编译失败。字节型重载同时也回避了浮点舍入。
        setCol(s, ImGuiCol.Text, TEXT);
        setCol(s, ImGuiCol.TextDisabled, TEXT_FAINT);
        setCol(s, ImGuiCol.WindowBg, BG_PANEL);
        setCol(s, ImGuiCol.ChildBg, BG_DEEP);
        setCol(s, ImGuiCol.PopupBg, BG_POPUP);
        setCol(s, ImGuiCol.Border, LINE);
        setCol(s, ImGuiCol.BorderShadow, 0x000000, 0f);        setCol(s, ImGuiCol.FrameBg, FRAME);
        setCol(s, ImGuiCol.FrameBgHovered, FRAME_HOVER);
        setCol(s, ImGuiCol.FrameBgActive, FRAME_ACTIVE);
        setCol(s, ImGuiCol.TitleBg, BG_PANEL);
        setCol(s, ImGuiCol.TitleBgActive, BG_DEEP);
        setCol(s, ImGuiCol.TitleBgCollapsed, BG_PANEL);
        setCol(s, ImGuiCol.MenuBarBg, BG_PANEL);
        setCol(s, ImGuiCol.ScrollbarBg, SCROLL_BG);
        setCol(s, ImGuiCol.ScrollbarGrab, SCROLL_GRAB);
        setCol(s, ImGuiCol.ScrollbarGrabHovered, SCROLL_HOVER);
        setCol(s, ImGuiCol.ScrollbarGrabActive, SCROLL_ACTIVE);
        // ---- 界面级强调：按 Blender 分工，这里全部用"选择蓝" ----
        // 出处：user_interface.inner_sel / interface.match = 0x4772b3
        // （早先版本把这些都给了橙，导致整界面发橙、失去层次）
        setCol(s, ImGuiCol.CheckMark, SELECT_BLUE);
        setCol(s, ImGuiCol.SliderGrab, 0x8A8A8A);
        setCol(s, ImGuiCol.SliderGrabActive, SELECT_BLUE);
        setCol(s, ImGuiCol.Button, BUTTON);
        setCol(s, ImGuiCol.ButtonHovered, BUTTON_HOVER);
        setCol(s, ImGuiCol.ButtonActive, BUTTON_ACTIVE);
        setCol(s, ImGuiCol.Header, HEADER);
        setCol(s, ImGuiCol.HeaderHovered, HEADER_HOVER);
        setCol(s, ImGuiCol.HeaderActive, HEADER_ACTIVE);
        // 分割线：Blender 用 editor_border 的深色，靠"比底色更暗"形成缝
        setCol(s, ImGuiCol.Separator, LINE_MID);
        setCol(s, ImGuiCol.SeparatorHovered, SELECT_BLUE, 0.55f);
        setCol(s, ImGuiCol.SeparatorActive, SELECT_BLUE);
        setCol(s, ImGuiCol.ResizeGrip, 0x4A4A4A, 0.55f);
        setCol(s, ImGuiCol.ResizeGripHovered, SELECT_BLUE, 0.7f);
        setCol(s, ImGuiCol.ResizeGripActive, SELECT_BLUE);
        setCol(s, ImGuiCol.InputTextCursor, CURSOR);
        // Tab 悬停：ImGui 无渐变过渡，三态之间靠"弱→强"拉开。
        // 悬停用低 alpha 的中性灰（Blender 的控件面是 #545454 全不透明，
        // 直接拿来做悬停会太重），按下用 #3D3D3D 与描边同色，读作"压平"。
        setCol(s, ImGuiCol.TabHovered, HEADER_HOVER, 0.25f);
        setCol(s, ImGuiCol.Tab, 0x262626);
        setCol(s, ImGuiCol.TabSelected, BG_PANEL);
        // 活动标签顶部的橙色条：DCC 观感的主要来源
        setCol(s, ImGuiCol.TabSelectedOverline, SELECT_BLUE);
        setCol(s, ImGuiCol.TabDimmed, 0x222222);
        setCol(s, ImGuiCol.TabDimmedSelected, 0x2A2A2A);
        setCol(s, ImGuiCol.TabDimmedSelectedOverline, SELECT_BLUE, 0.45f);
        setCol(s, ImGuiCol.DockingPreview, SELECT_BLUE, 0.65f);
        setCol(s, ImGuiCol.DockingEmptyBg, BG_DEEP);
        setCol(s, ImGuiCol.PlotLines, 0x9A9A9A);
        setCol(s, ImGuiCol.PlotLinesHovered, SELECT_BLUE_HI);
        setCol(s, ImGuiCol.PlotHistogram, 0x8A8A8A);
        setCol(s, ImGuiCol.PlotHistogramHovered, SELECT_BLUE_HI);
        // 表头底：比面板暗一档（表头是"标签条"不是"内容"）
        setCol(s, ImGuiCol.TableHeaderBg, 0x292929);
        setCol(s, ImGuiCol.TableBorderStrong, LINE_SOFT);
        setCol(s, ImGuiCol.TableBorderLight, 0x232323);
        setCol(s, ImGuiCol.TableRowBg, 0x000000, 0f);
        // 斑马纹：Blender 用叠加式 alpha，ImGui 是替换色，故给等亮度实色并压一点 alpha 避免过亮
        setCol(s, ImGuiCol.TableRowBgAlt, BG_ROW_ALT, 0.55f);
        setCol(s, ImGuiCol.TextLink, LINK);
        // 文本选区用 Blender 的"选择蓝"而非强调橙：与官方一致 ——
        // 橙表示"视口里被选中的物体/当前上下文"，文本级选中用蓝，
        // 这样橙色才不会被大面积高亮冲淡成普通配色。
        setCol(s, ImGuiCol.TextSelectedBg, SELECT_BG, 0.65f);
        // 层级树连线：用元素描边的同族色，比正文弱。ImGui 1.92 默认会画树连线，
        // 但主线是正文色（偏亮），在一片深灰里像网格纸；压到描边色即"能看到层级、不抢视线"。
        setCol(s, ImGuiCol.TreeLines, LINE);
        setCol(s, ImGuiCol.DragDropTarget, SELECT_BLUE);
        setCol(s, ImGuiCol.DragDropTargetBg, SELECT_BG, 0.5f);
        setCol(s, ImGuiCol.UnsavedMarker, UNSAVED);
        setCol(s, ImGuiCol.NavCursor, SELECT_BLUE);
        setCol(s, ImGuiCol.NavWindowingHighlight, SELECT_BLUE, 0.7f);
        setCol(s, ImGuiCol.NavWindowingDimBg, 0x000000, 0.25f);
        setCol(s, ImGuiCol.ModalWindowDimBg, 0x000000, 0.45f);
    }

    // ==================== 工具方法 ====================

    /** 把一个 {@code 0xRRGGBB} 色写进样式；alpha 以 0-1 给出。 */
    private static void setCol(ImGuiStyle s, int styleCol, int hexRgb) {
        setCol(s, styleCol, hexRgb, 1f);
    }

    /**
     * 把 {@code 0xRRGGBB} + alpha 写进样式。
     *
     * <p>走 {@code setColor(int, int, int, int, int)} 这个"字节分量"重载：
     * 绑定层把它声明为 {@code (r, g, b, a)} 各 0-255（I32 版本会按无符号处理）。
     * 这样不必经过 float[]，也避免浮点舍入带来的 ±1 色差。
     */
    private static void setCol(ImGuiStyle s, int styleCol, int hexRgb, float alpha) {
        int a = Math.round(Math.max(0f, Math.min(1f, alpha)) * 255f);
        s.setColor(styleCol,
            (hexRgb >> 16) & 0xFF,
            (hexRgb >> 8) & 0xFF,
            hexRgb & 0xFF,
            a);
    }

    /** 把 {@code 0xRRGGBB} 拆成 rgba 四分量（不透明），供自绘控件复用。 */
    public static float[] rgb(int hexRgb) {
        return rgb(hexRgb, 1f);
    }

    /** 把 {@code 0xRRGGBB} + 显式 alpha 拆成 rgba 四分量，供自绘控件复用。 */
    public static float[] rgb(int hexRgb, float alpha) {
        return new float[] {
            ((hexRgb >> 16) & 0xFF) / 255f,
            ((hexRgb >> 8) & 0xFF) / 255f,
            (hexRgb & 0xFF) / 255f,
            alpha < 0f ? 0f : (alpha > 1f ? 1f : alpha)
        };
    }

    /**
     * 把 {@code IM_COL32} 打包值（{@code 0xAABBGGRR}）转成 hex 文本。
     *
     * <p>与 {@link #hexOf} 的区别很重要：{@code hexOf} 收的是 {@code ImVec4}
     * （只能来自基础样式），本方法收的是 {@code ImGui.getColorU32(...)} 的返回值 ——
     * **那才是"这个色位此刻真正会画成什么颜色"**，因为它已经解析过当前窗口的颜色栈。
     *
     * <p>注意字节序：{@code IM_COL32} 红在最低字节，所以取分量时
     * 红用 {@code & 0xFF}、蓝用 {@code >>> 16}，与写 {@code 0xRRGGBB} 的直觉相反。
     */
    public static String hexOfU32(int packedArgb) {
        int r = packedArgb & 0xFF;
        int g = (packedArgb >>> 8) & 0xFF;
        int b = (packedArgb >>> 16) & 0xFF;
        return String.format("#%02X%02X%02X", r, g, b);
    }

    /** 从 {@code IM_COL32} 打包值里取 alpha（0-1）。 */
    public static float alphaOfU32(int packedArgb) {
        return ((packedArgb >>> 24) & 0xFF) / 255f;
    }

    /** 供界面显示与日志核对用的 hex 文本，例如 {@code #E87D0D}。 */
    public static String hex(int hexRgb) {
        return String.format("#%06X", hexRgb & 0xFFFFFF);
    }

    /**
     * 把当前样式里某一色位解析出的 {@code ImVec4} 转成 hex 文本，供主题测试页显示。
     *
     * <p>只在"确认样式里到底存了什么"时用（主题测试页）。注意
     * {@code getColor(int)} 返回的是**拷贝**（见类文档），所以这里读的是快照，不能改。
     */
    public static String hexOf(imgui.moulberry92.ImVec4 c) {
        if (c == null) return "?";
        int r = Math.round(c.x * 255f);
        int g = Math.round(c.y * 255f);
        int b = Math.round(c.z * 255f);
        return String.format("#%02X%02X%02X",
            Math.max(0, Math.min(255, r)),
            Math.max(0, Math.min(255, g)),
            Math.max(0, Math.min(255, b)));
    }

    /**
     * 把 {@code 0xRRGGBB} 直接打包成 {@code ImDrawList} 需要的 {@code IM_COL32} 值。
     *
     * <p>自绘控件用这个，不要写
     * {@code ImGui.getColorU32(ImGui.colorConvertFloat4ToU32(...))} ——
     * 那是把"浮点色 → 打包值"再交给"取样式色"绕一圈，
     * 既能编译又能跑，但读代码的人会以为这里在查样式表。
     * 实际上 ImGui 自带的 {@code colorConvertFloat4ToU32} 产出的就是 IM_COL32
     * （0xAABBGGRR，红在最低字节），这里只是把该打包逻辑写清楚：
     * {@code (a<<24)|(b<<16)|(g<<8)|r}。
     */
    public static int argb(int hexRgb, float alpha) {
        int a = Math.round(Math.max(0f, Math.min(1f, alpha)) * 255f);
        int r = (hexRgb >> 16) & 0xFF;
        int g = (hexRgb >> 8) & 0xFF;
        int b = hexRgb & 0xFF;
        return (a << 24) | (b << 16) | (g << 8) | r;
    }

    /** 不透明版本。 */
    public static int argb(int hexRgb) {
        return argb(hexRgb, 1f);
    }

    private static void pushCol(int styleCol, int hexRgb) {
        pushCol(styleCol, hexRgb, 1f);
    }

    /**
     * 压入一个样式色。
     *
     * <p><b>为什么用 {@code (int, int)} 这个"打包色"重载，而不用 float 四分量版本</b>：
     * 绑定里 {@code pushStyleColor} 有四个重载 —— {@code (int,int,int,int,int)}、
     * {@code (int,float,float,float,float)}、{@code (int,ImVec4)}、{@code (int,int)}。
     * 前两个的原生方法名相同（都编译到 {@code nPushStyleColor}），
     * 也就是说"参数到底是 0-255 字节还是 0-1 浮点"**只能靠约定**，
     * 从签名上无法区分；一旦用错，颜色会静默变成透明或垃圾值，不报错、不崩溃。
     *
     * <p>{@code (int, int)} 收 {@code IM_COL32}（{@code 0xAABBGGRR}）打包值，
     * 是唯一没有歧义的重载：它说的就是 ImGui 内部真正存储的 32 位格式，
     * 由 {@link #argb} 明确按位拼出来。少一个猜错的环节。
     *
     * <p>（注：{@code applyGlobal()} 走的是 {@code ImGuiStyle.setColor}，
     * 那是另一套 API，{@code (int,int,int,int,int)} 的 r/g/b/a 各 0-255 已由
     * javadoc 参数名确认，无需改动。）
     */
    private static void pushCol(int styleCol, int hexRgb, float alpha) {
        ImGui.pushStyleColor(styleCol, argb(hexRgb, alpha));
    }

    // ==================== 还原宿主主题 ====================

    /**
     * 把样式还原成宿主 Axiom 的主题（从"全局 DCC 模式"切回"跟随宿主"时调用）。
     *
     * <p><b>为什么用 Axiom 自己的 API 而不是我们自己备份/回写</b>：
     * {@code StyleManager.reset()} 会把基础样式整份拷回 ImGui 样式对象
     * （{@code StyleHelper.copyStyleValues(getBaseStyle(), getStyle())}），
     * 这是 Axiom 定义"什么是一份干净样式"的唯一权威 —— 我们备份的只是"改成 DCC 之前的样子"，
     * 中间用户若在 Axiom 样式编辑器里改过东西，我们的旧备份反而是过期的。
     *
     * <p>该方法通过反射调用，因为在编译期 Axiom 是 {@code compileOnly} 依赖、
     * 且不同 Axiom 版本里 {@code StyleManager} 的位置/签名可能变。
     * 反射失败时**不抛异常**：还原不成功最多是配色没变回去，
     * 不该让一个视觉选项把游戏搞崩。
     *
     * @return 是否成功调用到 Axiom 的重置入口
     */
    public static boolean restoreHostTheme() {
        globalApplied = false;
        try {
            Class<?> styleManager = Class.forName("com.moulberry.axiom.editor.styles.StyleManager");
            styleManager.getMethod("reset").invoke(null);
            return true;
        } catch (Throwable t) {
            // 记一笔就够了：这属于"锦上添花没成功"，不是致命错误。
            System.out.println("[Theorem] 还原 Axiom 主题失败（将保持当前样式）: " + t);
            return false;
        }
    }

    /** 全局 DCC 主题是否已施加（供配置页显示状态）。 */
    public static boolean isGlobalApplied() {
        return globalApplied;
    }
}
