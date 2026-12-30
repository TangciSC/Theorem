package com.morescript.tools.geonodes.ui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.morescript.tools.geonodes.core.GeoGraph;
import com.morescript.tools.geonodes.core.GeoLink;
import com.morescript.tools.geonodes.core.GeoNode;
import com.morescript.tools.geonodes.core.GeoNodeRegistry;
import com.morescript.tools.geonodes.core.LinkRules;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.WidgetKind;
import com.morescript.tools.geonodes.core.WidgetSpec;
// 复用旧 RuleGraph 的纯 Java 色带数据结构（ColorFunc 无 MC/ImGui 依赖）：
// 颜色渐变节点与 RampEditor 共享同一份 RampStop/RAMP_* 常量，避免两套色带语义漂移。
import com.morescript.tools.nodegraph.ColorFunc;
import net.minecraft.client.Minecraft;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 几何图持久化（Gson）：独立目录 {@code config/morescript/geometry/*.json}，与旧 RuleGraph
 * （{@code config/morescript/nodegraph/}）完全隔离、独立文件列表。
 *
 * <h2>分层（便于纯 Gson 单测）</h2>
 * <ul>
 *   <li><b>纯序列化</b>：{@link #toJson(GeoGraph)} / {@link #fromJson(String)} /
 *       {@link #snapshotCopy(GeoGraph)} / 全部 DTO 转换与 props 归一化——不碰 Minecraft，
 *       用临时 stub {@code net.minecraft.client.Minecraft} 即可 javac 编译 + 单测；</li>
 *   <li><b>文件 IO</b>：{@link #geometryDir()} / {@link #listGraphs()} / {@link #save} /
 *       {@link #load}——只有这四处使用 {@link Minecraft}。</li>
 * </ul>
 *
 * <h2>JSON schema（v1，架构 §9.1）</h2>
 * <pre>
 * { "version": 1, "name": "untitled",
 *   "nodes": [ { "id": 1, "type": "mesh_cube", "x": 0.0, "y": 0.0, "props": {...} } ],
 *   "links": [ { "id": 1, "fromNode": 1, "fromPortId": "mesh", "toNode": 2, "toPortId": "mesh" } ] }
 * </pre>
 *
 * <h2>加载策略</h2>
 * <ul>
 *   <li>只用内部 DTO 承接 Gson，绝不让 Gson 反射 core 可变类（避免绕过构造器不变量）；</li>
 *   <li>version 迁移显式分派（v1 即当前；高于当前版本打警告后尽力解析，低/缺失版本按 v1 处理）；</li>
 *   <li>props 按 {@link NodeDef} 端口/控件类型归一化：Double/List → Float/Integer/Boolean/float[3]/float[4]；
 *       未知键（无对应端口/控件、或未知节点类型）原样保留，不丢数据；</li>
 *   <li>未知节点类型保留 typeId（编辑器显示 unknown），不静默丢弃；</li>
 *   <li>非法连线交给 {@link LinkRules#sanitize} 清理并打日志（未知类型节点的连线保留）。</li>
 * </ul>
 */
public final class GeoGraphIo {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** 图名为空时的文件名/图名回退（与 GeoGraph.name 默认一致）。 */
    private static final String FALLBACK_NAME = "untitled";

    private static List<String> listCache;

    private GeoGraphIo() {}

    // ==================================================================
    // 文件 IO（唯一依赖 Minecraft 的部分）
    // ==================================================================

    /** 几何图目录：{@code <gameDirectory>/config/morescript/geometry/}（与旧 nodegraph 目录互不干扰）。 */
    public static Path geometryDir() {
        return Minecraft.getInstance().gameDirectory.toPath()
                .resolve("config").resolve("morescript").resolve("geometry");
    }

    /** 已保存图名列表（不含 .json，按字典序；带缓存，save 后自动失效）。 */
    public static List<String> listGraphs() {
        if (listCache != null) return listCache;
        List<String> names = new ArrayList<>();
        Path dir = geometryDir();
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
        } catch (Exception e) {
            System.err.println("[MoreScript] 几何图列表读取失败: " + e.getMessage());
        }
        listCache = List.copyOf(names);
        return listCache;
    }

    /** 图列表缓存失效（保存/外部改目录后调用；save 内部已自动调用）。 */
    public static void invalidateListCache() {
        listCache = null;
    }

    /**
     * 保存图到 {@code geometry/<清洗后名字>.json}。
     * <p>文件名清洗规则沿用旧系统：去掉 {@code \ / : * ? " < > |}，trim 后为空则回退 {@value #FALLBACK_NAME}。
     * 保存时把 {@code graph.name} 与 {@code graph.version} 同步为写盘值（保证 save→load 名字一致）。
     *
     * @return 是否保存成功（失败打 stderr，不抛异常）
     */
    public static boolean save(GeoGraph graph, String name) {
        if (graph == null) return false;
        try {
            Path dir = geometryDir();
            Files.createDirectories(dir);
            String display = (name == null || name.trim().isEmpty()) ? FALLBACK_NAME : name.trim();
            String safe = sanitizeFileName(display);
            graph.name = safe;
            graph.version = GeoGraph.CURRENT_VERSION;
            Path file = dir.resolve(safe + ".json");
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(toDto(graph), w);
            }
            invalidateListCache();
            return true;
        } catch (Exception e) {
            System.err.println("[MoreScript] 几何图保存失败: " + e.getMessage());
            return false;
        }
    }

    /**
     * 从 {@code geometry/<name>.json} 加载图。
     *
     * @param name 图名（不含 .json；内部会做同样的文件名清洗）
     * @return 图对象；文件不存在/解析失败返回 null
     */
    public static GeoGraph load(String name) {
        if (name == null || name.isEmpty()) return null;
        try {
            Path file = geometryDir().resolve(sanitizeFileName(name) + ".json");
            if (!Files.isRegularFile(file)) return null;
            String json = Files.readString(file, StandardCharsets.UTF_8);
            GeoGraph graph = fromJson(json);
            if (graph != null && (graph.name == null || graph.name.isEmpty())) graph.name = name;
            return graph;
        } catch (Exception e) {
            System.err.println("[MoreScript] 几何图加载失败: " + e.getMessage());
            return null;
        }
    }

    /** 文件名清洗（照旧 NodeGraphPersistence 的规则独立实现；不改旧类）。 */
    static String sanitizeFileName(String name) {
        String safe = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|]", "").trim();
        return safe.isEmpty() ? FALLBACK_NAME : safe;
    }

    // ==================================================================
    // 纯序列化（不依赖 Minecraft；可独立纯 Gson 单测）
    // ==================================================================

    /** 图 → JSON 字符串；null 图返回 null。 */
    public static String toJson(GeoGraph graph) {
        if (graph == null) return null;
        return GSON.toJson(toDto(graph));
    }

    /** JSON → 图（使用全局注册表做类型校验/归一化）。解析失败返回 null。 */
    public static GeoGraph fromJson(String json) {
        return fromJson(json, GeoNodeRegistry::defOf);
    }

    /**
     * JSON → 图（指定类型解析器，供自检/单元测试注入临时 NodeDef；null 回退全局注册表）。
     * <p>生产路径请用 {@link #fromJson(String)}。
     */
    public static GeoGraph fromJson(String json, Function<String, NodeDef> defSource) {
        if (json == null || json.isBlank()) return null;
        Function<String, NodeDef> source = defSource == null ? GeoNodeRegistry::defOf : defSource;

        GraphDto dto;
        try {
            dto = GSON.fromJson(json, GraphDto.class);
        } catch (RuntimeException e) {
            // JsonParseException / JsonSyntaxException / 类型不匹配等：损坏文件不应让编辑器崩溃
            System.err.println("[MoreScript] 几何图 JSON 解析失败: " + e.getMessage());
            return null;
        }
        if (dto == null) return null;

        // 1) version 迁移分派
        int rawVersion = dto.version <= 0 ? 1 : dto.version; // 缺失/0 视为 v1（旧文件兼容）
        migrate(dto, rawVersion);

        GeoGraph graph = new GeoGraph();
        graph.name = (dto.name == null || dto.name.isBlank()) ? FALLBACK_NAME : dto.name;
        graph.version = GeoGraph.CURRENT_VERSION;

        // 2) 节点（补齐重复/非法 id 时先预扫描最大 id，避免补发 id 撞上后续节点）
        List<NodeDto> dtoNodes = dto.nodes == null ? List.of() : dto.nodes;
        int maxNodeId = 0;
        for (NodeDto nd : dtoNodes) {
            if (nd != null) maxNodeId = Math.max(maxNodeId, nd.id);
        }
        int nextNodeId = maxNodeId + 1;
        Set<Integer> nodeIds = new HashSet<>();
        for (NodeDto nd : dtoNodes) {
            if (nd == null) continue;
            String typeId = (nd.type == null || nd.type.isBlank()) ? "unknown" : nd.type;
            int nodeId = nd.id;
            if (nodeId <= 0 || !nodeIds.add(nodeId)) {
                int fixed = nextNodeId++;
                System.err.println("[MoreScript] 几何图节点 id 非法/重复(" + nodeId + ", type=" + typeId
                        + ")，重新分配为 " + fixed);
                nodeId = fixed;
                nodeIds.add(nodeId);
            }
            NodeDef def = source.apply(typeId);
            if (LinkRules.isUnknown(def)) {
                // 未知类型：保留节点原始 typeId 与 props（供未来版本重新识别），编辑器显示 unknown
                System.err.println("[MoreScript] 几何节点类型未知，已保留: " + typeId + " (node=" + nodeId + ")");
            }
            GeoNode node = new GeoNode(nodeId, typeId, nd.x, nd.y);
            if (nd.props != null) {
                for (Map.Entry<String, Object> e : nd.props.entrySet()) {
                    if (e.getKey() == null) continue;
                    node.props.put(e.getKey(), normalizeProp(def, e.getKey(), e.getValue()));
                }
            }
            graph.nodes.add(node);
        }

        // 3) 连线（同样补发非法/重复 id）
        List<LinkDto> dtoLinks = dto.links == null ? List.of() : dto.links;
        int maxLinkId = 0;
        for (LinkDto ld : dtoLinks) {
            if (ld != null) maxLinkId = Math.max(maxLinkId, ld.id);
        }
        int nextLinkId = maxLinkId + 1;
        Set<Integer> linkIds = new HashSet<>();
        for (LinkDto ld : dtoLinks) {
            if (ld == null) continue;
            int linkId = ld.id;
            if (linkId <= 0 || !linkIds.add(linkId)) {
                int fixed = nextLinkId++;
                System.err.println("[MoreScript] 几何图连线 id 非法/重复(" + linkId + ")，重新分配为 " + fixed);
                linkId = fixed;
                linkIds.add(linkId);
            }
            graph.links.add(new GeoLink(linkId, ld.fromNode, ld.fromPortId, ld.toNode, ld.toPortId));
        }

        // 4) 非法连线清理（与编辑器/求值器共用同一规则；未知类型节点的连线保留）
        String hint = LinkRules.sanitize(graph, source);
        if (!hint.isEmpty()) {
            System.err.println("[MoreScript] 几何图加载清理连线: " + hint);
        }
        return graph;
    }

    /**
     * 撤销栈快照：JSON 往返深拷贝。
     * <p>走序列化而不是直接 {@link GeoGraph#copy()}，保证快照与"存盘→加载"语义完全一致
     * （props 归一化、非法连线清理行为一致），且不会与当前图共享任何可变数组。
     */
    public static GeoGraph snapshotCopy(GeoGraph graph) {
        if (graph == null) return null;
        return fromJson(toJson(graph));
    }

    // ==================================================================
    // DTO（只用于 Gson；与 core 可变类分离）
    // ==================================================================

    private record GraphDto(int version, String name, List<NodeDto> nodes, List<LinkDto> links) {}

    private record NodeDto(int id, String type, float x, float y, Map<String, Object> props) {}

    private record LinkDto(int id, int fromNode, String fromPortId, int toNode, String toPortId) {}

    private static GraphDto toDto(GeoGraph graph) {
        List<NodeDto> nodes = new ArrayList<>(graph.nodes.size());
        for (GeoNode n : graph.nodes) {
            Map<String, Object> props = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : n.props.entrySet()) {
                Object v = e.getValue();
                // 数值保持运行时类型交给 Gson（Float→1.0、Integer→2，JSON 均为数字；加载端统一归一化）
                if (v instanceof float[] f) props.put(e.getKey(), f.clone());
                else if (v instanceof int[] i) props.put(e.getKey(), i.clone());
                else if (v instanceof double[] d) props.put(e.getKey(), d.clone());
                else props.put(e.getKey(), v);
            }
            nodes.add(new NodeDto(n.id, n.typeId, n.x, n.y, props));
        }
        List<LinkDto> links = new ArrayList<>(graph.links.size());
        for (GeoLink l : graph.links) {
            links.add(new LinkDto(l.id, l.fromNode, l.fromPortId, l.toNode, l.toPortId));
        }
        return new GraphDto(graph.version, graph.name, nodes, links);
    }

    // ==================================================================
    // version 迁移
    // ==================================================================

    /**
     * schema 迁移显式分派：当前 v1；未来 v2 必须在 switch 里加显式迁移分支（不许只打日志）。
     * <p>高于当前版本的图：打警告后尽力按当前版本解析（未知字段会被忽略，但未知节点/未知 props 键仍保留）。
     */
    private static void migrate(GraphDto dto, int fromVersion) {
        switch (fromVersion) {
            case 1 -> {
                // v1 = 当前版本，无需迁移
            }
            default -> {
                if (fromVersion > GeoGraph.CURRENT_VERSION) {
                    System.err.println("[MoreScript] 几何图版本过高(v" + fromVersion + ", 当前 v"
                            + GeoGraph.CURRENT_VERSION + ")，按当前版本尽力解析，未知字段可能丢失");
                }
            }
        }
    }

    // ==================================================================
    // props 归一化（Gson 读出的 Double/List → 运行时 Float/Integer/Boolean/float[]）
    // ==================================================================

    /**
     * 按 NodeDef 的端口类型 / 节点级控件类型归一化一个 props 值。
     * <p>未知键（没有对应端口/控件，或节点类型未知）原样返回，保证未来版本/自定义数据不丢。
     */
    static Object normalizeProp(NodeDef def, String key, Object raw) {
        if (raw == null) return null;
        if (LinkRules.isUnknown(def)) return raw;

        // 1) 输入端口内嵌控件：约定 propKey == port.id（架构 §4.5），按端口 socket 类型归一化
        for (PortDef port : def.inputs()) {
            if (!port.id().equals(key)) continue;
            Object conv = normalizeBySocketType(port.type(), raw);
            return conv != null ? conv : raw;
        }
        // 2) 节点级控件（非端口属性）：按控件 kind 归一化
        for (WidgetSpec widget : def.widgets()) {
            if (!widget.propKey().equals(key)) continue;
            Object conv = normalizeByWidgetKind(widget.kind(), raw);
            return conv != null ? conv : raw;
        }
        return raw; // 未知键原样保留
    }

    private static Object normalizeBySocketType(SocketType type, Object raw) {
        return switch (type) {
            case FLOAT -> toFloat(raw);
            case INT -> toInt(raw);
            case BOOL -> toBool(raw);
            case VECTOR -> toFloatArray(raw, 3);
            case COLOR -> toFloatArray(raw, 4);
            case STRING, MENU -> raw instanceof String ? raw : String.valueOf(raw);
            case GEOMETRY -> null; // 几何不可持久化；保留原始值（不会出现）
        };
    }

    private static Object normalizeByWidgetKind(WidgetKind kind, Object raw) {
        return switch (kind) {
            case INT -> toInt(raw);
            case FLOAT, FLOAT_SLIDER -> toFloat(raw);
            case BOOL -> toBool(raw);
            case COMBO, TEXT -> raw instanceof String ? raw : String.valueOf(raw);
            case COLOR -> toFloatArray(raw, 4);
            case RAMP -> toRampStops(raw);
        };
    }

    /**
     * 色带 props 归一化：Gson 读出的 List&lt;Map&gt;（或已是 RampStop 的列表）→
     * {@code List<ColorFunc.RampStop>}（按 pos 升序）。
     * <p>无法识别时返回 null，调用方保留原始值（不丢用户数据；节点侧对非法 stops 有回退默认）。
     */
    private static Object toRampStops(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return null;
        ArrayList<ColorFunc.RampStop> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o instanceof ColorFunc.RampStop s) {
                out.add(s);
            } else if (o instanceof Map<?, ?> m) {
                ColorFunc.RampStop s = new ColorFunc.RampStop(
                        clamp01(toDouble(m.get("pos"), 0.0)),
                        clamp01(toDouble(m.get("r"), 0.0)),
                        clamp01(toDouble(m.get("g"), 0.0)),
                        clamp01(toDouble(m.get("b"), 0.0)),
                        clamp01(toDouble(m.get("a"), 1.0)));
                out.add(s);
            } else {
                return null; // 无法识别 → 保留原始，避免静默丢数据
            }
        }
        out.sort(Comparator.comparingDouble(s -> s.pos));
        return out;
    }

    private static double toDouble(Object raw, double def) {
        return raw instanceof Number n ? n.doubleValue() : def;
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v)) return 0.0;
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    private static Float toFloat(Object raw) {
        if (raw instanceof Number n) return n.floatValue();
        if (raw instanceof Boolean b) return b ? 1f : 0f;
        if (raw instanceof String s) {
            try {
                return Float.parseFloat(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer toInt(Object raw) {
        if (raw instanceof Number n) return n.intValue();
        if (raw instanceof Boolean b) return b ? 1 : 0;
        if (raw instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Boolean toBool(Object raw) {
        if (raw instanceof Boolean b) return b;
        if (raw instanceof Number n) return n.floatValue() != 0f;
        if (raw instanceof String s) {
            if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
            if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        }
        return null;
    }

    /**
     * 归一化 float[len]（VECTOR=3 / COLOR=4）：
     * 接受 float[]/double[]/int[]/List&lt;Number&gt;；标量广播（COLOR 的 alpha 补 1）；
     * 3 分量 → COLOR 时 alpha 补 1。无法归一化返回 null。
     */
    private static float[] toFloatArray(Object raw, int len) {
        float[] src = null;
        if (raw instanceof float[] f) {
            src = f.clone();
        } else if (raw instanceof double[] d) {
            src = new float[d.length];
            for (int i = 0; i < d.length; i++) src[i] = (float) d[i];
        } else if (raw instanceof int[] ia) {
            src = new float[ia.length];
            for (int i = 0; i < ia.length; i++) src[i] = ia[i];
        } else if (raw instanceof List<?> list) {
            src = new float[list.size()];
            for (int i = 0; i < list.size(); i++) {
                Object o = list.get(i);
                if (!(o instanceof Number n)) return null;
                src[i] = n.floatValue();
            }
        } else if (raw instanceof Number n) {
            float f = n.floatValue();
            float[] out = new float[len];
            java.util.Arrays.fill(out, f);
            if (len == 4) out[3] = 1f; // 标量 → COLOR：alpha = 1
            return out;
        }
        if (src == null) return null;
        if (src.length == len) return src;
        if (src.length == 3 && len == 4) return new float[]{src[0], src[1], src[2], 1f};
        if (src.length > len) return java.util.Arrays.copyOf(src, len);
        return null; // 分量不足（且不是 3→4 的补 alpha 特例）
    }
}
