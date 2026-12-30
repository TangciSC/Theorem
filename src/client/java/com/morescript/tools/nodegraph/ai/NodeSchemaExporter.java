package com.morescript.tools.nodegraph.ai;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.morescript.i18n.I18n;
import com.morescript.tools.nodegraph.RuleGraphModel;
import com.morescript.tools.nodegraph.RuleGraphModel.NodeTypeDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PortDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PortType;
import com.morescript.tools.nodegraph.RuleGraphModel.WidgetKind;
import com.morescript.tools.nodegraph.RuleGraphModel.WidgetSpec;

import java.util.List;
import java.util.Locale;

/**
 * 把节点库（{@link RuleGraphModel#NODE_TYPES}）导出成**给 LLM 看的节点 schema**，并组装 system prompt。
 *
 * <p><b>为什么这是 AI 功能的基石</b>：节点库是注册表驱动的，每条 {@link NodeTypeDef}
 * 已经包含了 AI 需要的全部信息 —— 输入/输出端口及类型、可设属性（控件种类/取值范围/
 * 枚举选项/默认值）。所以"教会模型怎么用这个编辑器"不需要另写文档，直接把这个注册表
 * 序列化即可；新增节点类型时 AI 的能力**自动**跟上，不会漂移。
 *
 * <p><b>提示词的三条设计约束</b>（{@code GraphAgent} 只在会话开头拼一次 system prompt，
 * 之后整段复用，所以这段文本质量 = AI 能力的上限）：
 * <ol>
 *   <li><b>分节且顺序固定</b>：身份/任务 → 图 JSON 结构 → 属性写法 → 连线规则 → 工作方式 →
 *       节点库清单。小节之间没有随机内容、没有时间/版本/计数器，前缀逐字节稳定 —— provider 的
 *       KV cache 按前缀匹配，提示词抖动会让整段缓存失效。</li>
 *   <li><b>输出确定性</b>：所有文本只依赖注册表自身的顺序（{@code NODE_TYPES} 的注册顺序、
 *       {@code inputs()/outputs()/widgets()} 的列表顺序、{@link PortType} 的枚举声明顺序），
 *       代码里不遍历任何 HashMap/HashSet，因此同一份注册表数据每次生成的字节完全一致。</li>
 *   <li><b>紧凑但不丢信息</b>：节点库清单是提示词里最大的一块，采用 {@code 下标:类型}、
 *       连续同类端口折叠（{@code 0-5:N}）、{@code 键:种类 范围=默认值} 等压缩写法（每个节点
 *       从 ~210 字降到 ~180 字，全库省约 15%）；但**每个节点类型的每个属性键都必须出现在
 *       清单里** —— 模型看不见键名就会自己编（GraphTools 只接受注册表声明过的键，编出来的
 *       键会被拒收、白白浪费一轮工具调用）。</li>
 * </ol>
 *
 * <p>导出的是**紧凑文本**而非 JSON：模型对这类结构化清单的阅读成本更低，且全量导出也只有几 KB。
 */
public final class NodeSchemaExporter {

    private static final Gson GSON = new Gson();

    private NodeSchemaExporter() {}

    // ==================================================================
    // 提示词各小节（固定顺序、纯静态文本；组装顺序见 buildSystemPrompt）
    // ==================================================================

    /** ① 身份与任务：先讲清"你是什么、产出什么、有哪些工具"，后面所有规则都挂在这一段上。 */
    private static final String S_IDENTITY = """
        你是 MoreScript 节点图的编辑助手：节点图用节点和连线描述「怎么生成 Minecraft 建筑的形状与配色」，
        你通过工具直接读写用户当前打开的图，而不是让用户自己拖节点。
        工具：get_graph 读图、add_node 加节点、set_props 改属性、connect/disconnect 连线、
        remove_node 删节点、clear_graph 清空、auto_layout 排版、get_node_preview 看某个节点的输出预览图。
        用中文简短回答，说明你加了哪些节点、这条链为什么能得到想要的效果。
        """;

    /** ② 图 JSON 结构：给的是一张**真实可用的最小图**（含扇出），模型照着抄就不会连错方向。 */
    private static final String S_GRAPH_JSON = """
        ## 图的 JSON 结构
        get_graph 返回的（也是规则文件保存的）结构如下，这就是一张「坐标 → 噪声 → 渐变色 → 笔刷输出」的最小可用图：
        {"nodes":[
         {"id":1,"type":"position","x":0,"y":0},
         {"id":2,"type":"perlin_noise","x":260,"y":0,"props":{"scale_val":5,"detail_val":6}},
         {"id":3,"type":"color_ramp","x":520,"y":0,"props":{"interp":"linear"}},
         {"id":4,"type":"brush_output","x":780,"y":0}],
         "links":[
         {"id":1,"fromNode":1,"fromPort":0,"toNode":2,"toPort":0},
         {"id":2,"fromNode":2,"fromPort":0,"toNode":3,"toPort":0},
         {"id":3,"fromNode":2,"fromPort":0,"toNode":4,"toPort":0},
         {"id":4,"fromNode":3,"fromPort":0,"toNode":4,"toPort":1}]}
        - nodes[].id / links[].id 唯一且 >= 1，由 add_node / connect 自动分配并在返回值里给出，不要自己编号
        - nodes[].type 必须是节点库清单里的 type_id；nodes[].props 可省略（省略 = 全部用默认值）
        - x/y 是画布坐标，可省略（工具会把新节点错开摆放），最后调一次 auto_layout 统一排版
        - links[] 一项 = 上游 fromNode 的第 fromPort 个输出 → 下游 toNode 的第 toPort 个输入
        - 例子里 #2 的输出扇出到了两条支路：一条算高度（Fac），一条算颜色（Color）
        """;

    /**
     * ③ 属性写法：每种控件各给一个具体例子。
     * 色带/曲线的字段名取自 RuleGraphProps 归一化时实际接受的结构（pos/r/g/b/a、通道→控制点），
     * 不是想当然的写法 —— 写错结构不会报错，只会静默退回默认值。
     */
    private static final String S_PROPS = """
        ## 属性（props）写法
        - 键名必须逐字取自该类型清单 `props:` 后列出的键，不要自造（未知键会被工具拒收并回一条 warning）
        - 数值（INT/FLOAT）写数字：{"scale_val":4.5,"detail_val":6}；布尔（BOOL）写 true/false：{"clamp":true}
        - 枚举（COMBO）写字符串，取值必须严格来自该类型清单的 `[...]`：{"interp":"linear"}、{"blend":"multiply"}
        - 颜色（COLOR）写三个 0..1 分量：{"color":[0.2,0.6,1.0]}（0=黑、1=白；颜色最终按相近度匹配成游戏内方块）
        - 色带（RAMP：color_ramp 的 ramp / ramp_color）写色标数组，每项一个位置 0..1 加一个颜色：
          {"ramp":[{"pos":0,"r":0,"g":0,"b":0},{"pos":0.5,"r":0.6,"g":0.3,"b":0.1},{"pos":1,"r":1,"g":1,"b":1}]}
        - 曲线（CURVE：float_curve / rgb_curves 的 curve）写「通道 → 控制点」两层数组，控制点 [x,y] 均为 0..1：
          {"curve":[[[0,0],[0.5,0.8],[1,1]]]}（rgb_curves 有 R/G/B 三条通道加一条组合通道，只给一条时其余保持恒等）
        - 清单里 `起..止` 是编辑器滑条的范围（尽量落在其中），`=v` 是默认值；不设的属性自动用默认值，不要为了写全而填满
        - 布尔属性 heat 只切换编辑器预览的着色（热力/灰度），不影响笔刷结果
        - 只改几个属性时用 set_props（可只给要改的键），不要删掉节点重加
        """;

    /** ④ 连线规则：端口寻址方式、方向与类型相容、输入单连接、以及"终点必须是 brush_output"。 */
    private static final String S_LINKS = """
        ## 连线规则
        - 端口用下标寻址，下标从 0 开始：清单 `in:` 的第 k 项就是 toPort=k（`0-5:N` 表示 0~5 号都是 N）
        - 只能「上游输出 → 下游输入」，方向不能反，也不能自连（fromNode == toNode）
        - 类型必须相容：相同类型可连；NUMBER 与 VECTOR 之间可隐式转换（N→V 广播成 [n,n,n]，V→N 取三分量均值）；
          其余组合会被工具拒绝并返回错误信息
        - 一个输入端口只能有一条连线（对同一输入重复 connect 会替换旧连线）；一个输出端口可以扇出到多个输入
        - 图的终点是 brush_output，**最终结果必须接到它上面**：它没有输出端口，只能接进来、不能连出去；
          输入 0 = 高度场/强度（NUMBER，按 0..1 截断），输入 1 = 着色（VECTOR 的 [r,g,b]）
        - 没接进 brush_output 上游的节点等于白加；本助手生成的图统一只放一个 brush_output
        """;

    /** ⑤ 工作方式：把"先想数据流、逐节点搭、收尾排版复查"这套流程讲成可执行步骤。 */
    private static final String S_WORKFLOW = """
        ## 工作方式（按顺序做，不要跳步）

        ### 核心纪律：先小后大，边搭边看
        你**看不见**节点的实际效果 —— 节点名和参数名只是名字，同样的参数在不同组合下差别很大。
        所以不要一次性把整张图搭完再回头调：那样你手里只有一堆没有验证过的假设，
        最后必然陷入"反复改参数但不知道对不对"的消耗。正确做法是**分层搭建、每层验证**：

        1. 先 get_graph 看现状（除非用户明确要求新建/清空）。已有节点不要重复添加
        2. **搭骨架**：只搭主干（坐标 → 主噪声 → 输出），立刻 connect 到 brush_output 跑通整条链。
           这一步**不要**碰配色、细节、辅助层
        3. **看骨架**：get_node_preview 主噪声（用 low 档）确认它的纹理疏密/分布方向对不对。
           不对就**只调这个节点**（scale_val / detail_val / roughness_val 之类），调完再看一次
        4. 骨架满意后**再加下一层**：配色、遮罩、细节层各加一层，每加一层看一次该层的输出
        5. 收尾：auto_layout 排版，再 get_graph 复查「每条支路都汇进 brush_output、没有空转节点」

        ### 用预览代替猜测
        - 想看效果就 get_node_preview(nodeId, detail)；调纹理疏密、灰度分布、色带落点这类
          "要看了才知道"的参数，先看一眼再改 —— 一次看图胜过三轮瞎猜
        - **档位按需选，别默认高档**：low 最省，看整体明暗/疏密分布足够；mid 是默认；
          只有要判断细节结构或色带精确落点时才用 high。不要每个节点都看，也不要反复重看没改动的节点
        - 预览只反映**该节点自己的输出**，不是整张图最终的样子

        ### 搭建规则
        - 数据流方向：坐标 position → 噪声/图案（perlin_noise、voronoi_noise、checker…）
          → 运算与配色（math、map_range、clamp、mix、color_ramp）→ brush_output。
          高度场走 NUMBER，配色走 VECTOR；「用噪声控制颜色」就是把同一个输出扇出到两条支路
        - 逐节点搭建：add_node 拿到返回的 nodeId，再 connect；端口下标对着清单数，不要凭印象
        - 参数一次给对：枚举值、颜色分量、整数/浮点类型都要符合清单约束；拿不准就用默认值，不要编造
        - **想让纹理"整体"转个方向、缩放或错位，用 mapping 节点**：它接在 position 与噪声之间，
          一次改完影响所有下游噪声，比逐个噪声调 scale_val 省事得多（后者还做不到旋转方向）
        - 需要判断朝向、距离衰减、归一化时用 vector_math（length 做距中心衰减最常见）
        - **坐标系 = Minecraft 语义，不是 Blender**：
          position 节点输出世界坐标 (X 东西, Y 高度, Z 南北)。
          mapping 的 loc_x/loc_y/loc_z 与 rot_x/rot_y/rot_z 都按这个轴向解释 ——
          **loc_y 是上下移动、rot_y 是水平转方向**（rot_x 绕东西轴前后翻、rot_z 绕南北轴左右倾）。
          噪声的 scale 三个分量也按这个顺序：scale_y 控制"高度方向"的疏密。
          默认的二维预览铺在 XZ 水平面上、Y 取中间切片，所以预览所见与放下去的样子一致
        - **噪声怎么选**（避免挑到功能重叠的节点白费一轮）：
          · `perlin_noise` 与 `simplex_noise` 参数几乎相同、都是分形叠加，**区别只在底层网格**：
            前者是经典柏林噪声（轴向可能有方格感），后者无方向性伪影（石材/地形更自然）。
            要"自然"就用 simplex，要"经典噪声味"就用 perlin；**不要两个都加**。
          · `warp_noise` 不是"又一个噪声"，而是**坐标域变换**：用噪声推扭坐标本身。
            做大理石、木纹、云彩、风化痕迹时用它 —— 它也能接在 voronoi/checker 前面，
            把任意下游纹理揉出有机形变（这是 `perlin_noise` 自带的 distortion 做不到的：
            后者只作用于自身）。域扭曲的"纹理缩放"请调 `scale_val`，`freq_val` 只影响扭曲尺度
          · `curl_noise` 输出的是**归一化方向场**（恒为单位长度），适合旋涡/流体感；
            它没有幅度信息，要做"强度"请接 `vector_math` 或再乘一个噪声
        - 能一条链解决就别堆节点：最小可用图 = 一个噪声 + 一个 color_ramp + brush_output

        ### 收尾
        用中文说清：加了哪些节点、这条链为什么能得到想要的效果、以及**下一步可以调哪个参数**
        （用户多半会想接着微调，给出明确的旋钮比让他自己找更省事）
        """;

    // ==================================================================
    // 公开接口（签名保持不变：GraphAgent / 自检代码依赖它们）
    // ==================================================================

    /** 节点类型总数（供 UI 显示/自检）。 */
    public static int typeCount() {
        return RuleGraphModel.NODE_TYPES.size();
    }

    /**
     * 生成完整的节点库说明文本。
     *
     * <p>格式（每行一个节点类型，按注册表顺序；`in:`/`out:` 无端口时写 `-`，无属性时省略 `props:` 段，
     * 行首图例解释写法）：
     * <pre>
     * type_id 显示名 | in: 0:V,1-8:N | out: 0:N,1:V | props: scale_val:FLOAT -5..5=5(in2), type:COMBO[fbm|...]
     * </pre>
     *
     * <p>压缩规则（导出体积是主要开销，但**任何属性键都不省略**）：
     * <ul>
     *   <li>端口类型用单行简称（N=NUMBER / V=VECTOR / …），图例只列注册表里实际用到的类型；</li>
     *   <li>连续同类型的端口折叠成 `起-止:类型`，例如 map_range 的 12 个输入只会写两段；</li>
     *   <li>属性写成 `键:种类 范围=默认值`，枚举值列表 `[a|b|c]` 全量保留（首项即默认值，
     *       与 RuleGraphModel 里 eval/预览的 strProp 默认值一致）；</li>
     *   <li>`(inN)` 标出该属性就是输入端口 N 未连线时的取值，`(仅p=v)` 标出互斥变体。</li>
     * </ul>
     */
    public static String buildLibraryText() {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("## 可用节点类型（共 ").append(typeCount()).append(" 种，按注册表顺序）\n");
        sb.append("行格式：`type_id 显示名 | in: 输入端口 | out: 输出端口 | props: 可设属性`；无端口时写 `-`\n");
        sb.append("- 端口写法 `下标:类型`，连续同类型折叠为 `起-止:类型`；类型：").append(portLegend()).append('\n');
        sb.append("- 属性写法 `键:种类[约束]=默认值`：FLOAT/INT 数值（`起..止`=滑条范围）、BOOL、");
        sb.append("COMBO 枚举（`[a|b|c]`=全部合法取值，首项即默认值）、COLOR（`=[r,g,b]`，0..1）、RAMP 色带、CURVE 曲线\n");
        sb.append("- `(inN)` = 该属性就是输入端口 N 未连线时的取值（连了线以连线为准）；");
        sb.append("`(仅p=v)` = 只有属性 p 取 v 时该属性才生效：同一行的多个属性是互斥写法，只需设其中一个\n");
        sb.append("- 端口会随属性变化的节点：").append(dynamicPortNodes());
        sb.append("；连到当时不可用的端口不会报错，但那条支路等于没接（如 map_range 的 6-11 要 data_type=vector）\n");
        sb.append("- RAMP/CURVE 的数组结构见上文「属性（props）写法」；属性不设即用默认值\n\n");
        for (NodeTypeDef d : RuleGraphModel.NODE_TYPES) {
            // 只依赖注册表顺序（List）与控件列表顺序，不依赖任何 Map 迭代，保证逐字节可复现
            sb.append(d.id()).append(' ').append(label(d.titleKey()));
            sb.append(" | in: ").append(ports(d.inputs()));
            sb.append(" | out: ").append(ports(d.outputs()));
            String w = widgets(d.widgets());
            if (!w.isEmpty()) sb.append(" | props: ").append(w);
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * 生成「身份/任务 + 图 JSON + 属性写法 + 连线规则 + 工作方式 +（可选）节点库」的完整系统提示。
     *
     * <p>小节顺序固定且内容全部是静态文本（无随机、无时间），因此同一版本的前缀逐字节稳定、
     * 可直接命中 KV cache。节点库放在**最后**：它最长，放尾部能让前面稳定的规则段落更早命中缓存。
     *
     * @param includeLibrary 是否附上节点库清单（图操作类对话可省，省 token）
     */
    public static String buildSystemPrompt(boolean includeLibrary) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append(S_IDENTITY).append('\n');
        sb.append(S_GRAPH_JSON).append('\n');
        sb.append(S_PROPS).append('\n');
        sb.append(S_LINKS).append('\n');
        sb.append(S_WORKFLOW).append('\n');
        if (includeLibrary) {
            sb.append(buildLibraryText());
        }
        return sb.toString();
    }

    // ==================================================================
    // 清单片段组装（全部为纯函数：只读注册表，不持有状态）
    // ==================================================================

    /** i18n 键 → 可读名（取末段并去掉下划线；取不到时回退为键名本身）。 */
    private static String label(String i18nKey) {
        if (i18nKey == null || i18nKey.isEmpty()) return "?";
        try {
            String s = I18n.get(i18nKey);
            // I18n.get 对缺失键通常回显键名本身；此时退化为末段短名，避免 prompt 里全是长键
            if (s != null && !s.isEmpty() && !s.equals(i18nKey)) return s;
        } catch (Throwable ignored) {
        }
        int dot = i18nKey.lastIndexOf('.');
        String tail = dot >= 0 ? i18nKey.substring(dot + 1) : i18nKey;
        return tail.replace('_', ' ');
    }

    /**
     * 端口列表 → `下标:类型`；连续同类型折叠为 `起-止:类型`（map_range 那种 12 端口节点能省一大截）。
     * 空列表写 `-`（该节点没有端口）。
     */
    private static String ports(List<PortDef> list) {
        if (list == null || list.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < list.size()) {
            PortType t = list.get(i).type();
            int j = i;
            while (j + 1 < list.size() && list.get(j + 1).type() == t) j++;
            if (sb.length() > 0) sb.append(',');
            sb.append(i);
            if (j > i) sb.append('-').append(j);
            sb.append(':').append(shortType(t));
            i = j + 1;
        }
        return sb.toString();
    }

    /** 属性列表 → `键:种类 范围=默认值(inN)(仅p=v)`；每个声明了 propKey 的控件都会出现（不丢键）。 */
    private static String widgets(List<WidgetSpec> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (WidgetSpec w : list) {
            // 只导出"值控件"：标题/提示类控件（propKey 为空）不产生属性，跳过
            if (w.propKey() == null) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(w.propKey()).append(':').append(kindName(w.kind()));
            switch (w.kind()) {
                // 范围与默认值压成 `起..止=v`；范围为空（min==max）时只留默认值
                case INT, FLOAT, FLOAT_SLIDER -> {
                    if (w.max() > w.min()) sb.append(' ').append(fmt(w.min())).append("..").append(fmt(w.max()));
                    sb.append('=').append(fmt(w.defaultVal()));
                }
                case BOOL -> sb.append('=').append(w.defaultVal() != 0f);
                case COMBO -> {
                    // 枚举全量导出：模型必须能从清单里抄到合法取值，否则就会编
                    sb.append('[');
                    String[] vals = w.comboValues();
                    if (vals != null) {
                        for (int i = 0; i < vals.length; i++) {
                            if (i > 0) sb.append('|');
                            sb.append(vals[i]);
                        }
                    }
                    sb.append(']');
                }
                case COLOR -> {
                    float[] c = w.colorDefault();
                    sb.append("=[").append(fmt(c[0])).append(',').append(fmt(c[1]))
                      .append(',').append(fmt(c[2])).append(']');
                }
                // 色带/曲线的数组结构在「属性写法」一节统一给例子，行里只标种类，避免重复占体积
                case RAMP, CURVE -> { }
            }
            // 该属性与某输入端口同参（未连线时取它，连了线以连线为准）
            if (w.portIdx() >= 0) sb.append("(in").append(w.portIdx()).append(')');
            // 条件可见性：说明该属性只在某个枚举值下生效，避免模型同时设互斥变体
            if (w.visibleProp() != null) {
                sb.append("(仅").append(w.visibleProp()).append('=').append(w.visibleValue()).append(')');
            }
        }
        return sb.toString();
    }

    /** 端口类型 → 清单里的简称（表格固定；图例只列注册表实际用到的类型）。 */
    private static String shortType(PortType t) {
        return switch (t) {
            case BOOL -> "B";
            case NODE_DATA -> "ND";
            case DIRECTION -> "DIR";
            case TRANSFORM -> "TRF";
            case PART -> "PART";
            case NUMBER -> "N";
            case VECTOR -> "V";
        };
    }

    /**
     * 端口可用性随属性变化的节点类型（注册表里声明了 available 函数的那些，如 map_range 按
     * data_type、噪声节点按 dimensions/type 显隐端口）。动态生成而不是写死，注册表变了清单自动跟上。
     */
    private static String dynamicPortNodes() {
        StringBuilder sb = new StringBuilder();
        for (NodeTypeDef d : RuleGraphModel.NODE_TYPES) {
            if (d.available() == null) continue;   // 无可用性函数 = 全部端口恒定可用
            if (sb.length() > 0) sb.append('、');
            sb.append(d.id());
        }
        return sb.length() == 0 ? "（无）" : sb.toString();
    }

    /** 端口类型图例（只列注册表实际用到的类型，按枚举声明顺序 → 输出稳定）。 */
    private static String portLegend() {
        StringBuilder sb = new StringBuilder();
        for (PortType t : PortType.values()) {
            if (!typeUsed(t)) continue;
            if (sb.length() > 0) sb.append('、');
            sb.append(shortType(t)).append('=').append(gloss(t));
        }
        return sb.length() == 0 ? "（无）" : sb.toString();
    }

    /** 端口类型的中文说明（新类型在注册表里出现时自动进入图例）。 */
    private static String gloss(PortType t) {
        return switch (t) {
            case NUMBER -> "NUMBER（单个数值）";
            case VECTOR -> "VECTOR（三分量 [x,y,z]，也用来表示颜色 [r,g,b]，0..1）";
            case BOOL -> "BOOL（true/false）";
            case NODE_DATA -> "NODE_DATA（几何数据）";
            case DIRECTION -> "DIRECTION（方向）";
            case TRANSFORM -> "TRANSFORM（变换）";
            case PART -> "PART（分块）";
        };
    }

    /** 某端口类型是否被注册表里的任何节点用到（决定图例要不要列它）。 */
    private static boolean typeUsed(PortType t) {
        for (NodeTypeDef d : RuleGraphModel.NODE_TYPES) {
            for (PortDef p : d.inputs()) if (p.type() == t) return true;
            for (PortDef p : d.outputs()) if (p.type() == t) return true;
        }
        return false;
    }

    private static String kindName(WidgetKind k) {
        return switch (k) {
            case INT -> "INT";
            case FLOAT -> "FLOAT";
            case FLOAT_SLIDER -> "FLOAT";
            case BOOL -> "BOOL";
            case COMBO -> "COMBO";
            case COLOR -> "COLOR";
            case RAMP -> "RAMP";
            case CURVE -> "CURVE";
            // TEXT 是字符串型属性（表达式）。AI 侧按 STRING 处理：值必须带引号。
            case TEXT -> "STRING";
        };
    }

    /** 去掉多余小数位（0.5000 → 0.5、2.0000 → 2），既好读又减小 prompt 体积。 */
    private static String fmt(float v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e6) return String.valueOf((long) v);
        if (Math.abs(v) >= 1e6f || (v != 0f && Math.abs(v) < 1e-4f)) {
            return String.format(Locale.ROOT, "%.4g", v);   // 极端量级退回有效数字写法
        }
        String s = String.format(Locale.ROOT, "%.4f", v);
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '0') end--;
        if (end > 0 && s.charAt(end - 1) == '.') end--;
        return s.substring(0, end);
    }

    /** 导出机器的节点类型 id 集合（供工具层校验，避免模型编造类型）。 */
    public static JsonArray typeIds() {
        JsonArray arr = new JsonArray();
        for (NodeTypeDef d : RuleGraphModel.NODE_TYPES) arr.add(d.id());
        return arr;
    }

    /** 某节点类型是否存在于注册表。 */
    public static boolean hasType(String type) {
        return RuleGraphModel.defOf(type) != null;
    }

    /** 声音调试用：把节点库导成 JSON（便于外部查看/单测）。 */
    public static String buildLibraryJson() {
        JsonObject root = new JsonObject();
        JsonArray arr = new JsonArray();
        for (NodeTypeDef d : RuleGraphModel.NODE_TYPES) {
            JsonObject o = new JsonObject();
            o.addProperty("id", d.id());
            o.addProperty("title", label(d.titleKey()));
            JsonArray ins = new JsonArray();
            for (PortDef p : d.inputs()) ins.add(p.type().name());
            o.add("inputs", ins);
            JsonArray outs = new JsonArray();
            for (PortDef p : d.outputs()) outs.add(p.type().name());
            o.add("outputs", outs);
            JsonArray ws = new JsonArray();
            for (WidgetSpec w : d.widgets()) {
                if (w.propKey() == null) continue;
                JsonObject wo = new JsonObject();
                wo.addProperty("key", w.propKey());
                wo.addProperty("kind", w.kind().name());
                ws.add(wo);
            }
            o.add("props", ws);
            arr.add(o);
        }
        root.add("types", arr);
        return GSON.toJson(root);
    }
}
