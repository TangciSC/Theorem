package com.morescript.tools.nodegraph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.morescript.tools.nodegraph.ColorFunc.RampStop;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleLink;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;

/**
 * RuleGraph props 类型安全拷贝/归一化。
 *
 * 背景: RuleNode.props 是 Map&lt;String,Object&gt;, Gson 序列化/反序列化会把
 * double[] 变成 ArrayList&lt;Double&gt;、把 RampStop 变成 LinkedTreeMap、
 * 把 curves 变成多层 List —— 导致 colorProp/rampStops/curvePts 类型检查失败
 * 并静默回退默认值(世界笔刷颜色异常的直接原因)。
 *
 * 本类提供两种入口:
 * - copyGraph: 保留运行时类型的深拷贝(笔刷落笔快照使用, 不经过 Gson)
 * - normalizeGraph: 将 Gson 反序列化后的 props 归一化为运行时类型(规则文件加载/撤销重做后调用)
 */
public final class RuleGraphProps {

    private RuleGraphProps() {}

    /** 类型保持式深拷贝。 */
    public static RuleGraph copyGraph(RuleGraph src) {
        if (src == null) return null;
        RuleGraph out = new RuleGraph();
        out.name = src.name;
        out.version = src.version;
        if (src.nodes != null) {
            for (RuleNode n : src.nodes) {
                RuleNode cn = new RuleNode(n.id, n.type);
                cn.x = n.x;
                cn.y = n.y;
                cn.props = copyProps(n.props);
                out.nodes.add(cn);
            }
        }
        if (src.links != null) {
            for (RuleLink l : src.links) {
                out.links.add(new RuleLink(l.id, l.fromNode, l.fromPort, l.toNode, l.toPort));
            }
        }
        normalizeGraph(out);
        return out;
    }

    /** 将 Gson 反序列化产生的 List/Map 结构归一化为节点算法期望的运行时类型。 */
    public static void normalizeGraph(RuleGraph g) {
        if (g == null || g.nodes == null) return;
        for (RuleNode n : g.nodes) {
            if (n.props == null) {
                n.props = new HashMap<>();
                continue;
            }
            for (Map.Entry<String, Object> e : n.props.entrySet()) {
                e.setValue(normalizeProp(e.getKey(), e.getValue()));
            }
        }
    }

    // ==================== 拷贝 ====================

    private static Map<String, Object> copyProps(Map<String, Object> src) {
        Map<String, Object> out = new HashMap<>();
        if (src == null) return out;
        for (Map.Entry<String, Object> e : src.entrySet()) {
            out.put(e.getKey(), copyProp(e.getValue()));
        }
        return out;
    }

    private static Object copyProp(Object v) {
        if (v == null) return null;
        if (v instanceof double[] arr) return arr.clone();
        if (v instanceof float[] arr) return arr.clone();
        if (v instanceof int[] arr) return arr.clone();
        if (v instanceof long[] arr) return arr.clone();
        if (v instanceof short[] arr) return arr.clone();
        if (v instanceof byte[] arr) return arr.clone();
        if (v instanceof boolean[] arr) return arr.clone();
        if (v instanceof char[] arr) return arr.clone();
        if (v instanceof RampStop s) return new RampStop(s.pos, s.r, s.g, s.b, s.a);
        if (v instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object o : list) out.add(copyProp(o));
            return out;
        }
        if (v instanceof Map<?, ?> map) {
            Map<Object, Object> out = new HashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) out.put(e.getKey(), copyProp(e.getValue()));
            return out;
        }
        return v;
    }

    // ==================== 归一化 ====================

    private static Object normalizeProp(String key, Object v) {
        if (v == null) return null;
        if ("stops".equals(key)) return normalizeStops(v);
        if ("curves".equals(key)) return normalizeCurves(v);
        if (v instanceof List<?> list && isNumberList(list)) return toDoubleArray(list);
        if (v instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object o : list) out.add(normalizeProp(key, o));
            return out;
        }
        if (v instanceof Map<?, ?> map && isRampStopMap(map)) return rampStopFromMap(map);
        if (v instanceof Map<?, ?> map) {
            Map<Object, Object> out = new HashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) out.put(e.getKey(), normalizeProp(key, e.getValue()));
            return out;
        }
        if (v instanceof double[] arr) return arr.clone();
        if (v instanceof float[] arr) return arr.clone();
        if (v instanceof int[] arr) return arr.clone();
        if (v instanceof long[] arr) return arr.clone();
        if (v instanceof RampStop s) return new RampStop(s.pos, s.r, s.g, s.b, s.a);
        return v;
    }

    private static Object normalizeStops(Object v) {
        if (!(v instanceof List<?> list)) return v;
        List<RampStop> out = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o instanceof RampStop s) {
                out.add(new RampStop(s.pos, s.r, s.g, s.b, s.a));
            } else if (o instanceof Map<?, ?> map && isRampStopMap(map)) {
                out.add(rampStopFromMap(map));
            } else if (o instanceof List<?> nums && isNumberList(nums)) {
                double[] d = toDoubleArray(nums);
                if (d.length >= 5) out.add(new RampStop(d[0], d[1], d[2], d[3], d[4]));
            }
        }
        return out;
    }

    /** curves: 运行时 = List<List<double[]>>(通道 → 点 → 7 分量); Gson 后为多层 List<Number>。 */
    private static Object normalizeCurves(Object v) {
        if (!(v instanceof List<?> outer)) return v;
        List<List<double[]>> channels = new ArrayList<>();
        for (Object o : outer) {
            if (!(o instanceof List<?> channel)) continue;
            List<double[]> points = new ArrayList<>();
            for (Object p : channel) {
                if (p instanceof double[] arr) {
                    points.add(arr.clone());
                } else if (p instanceof List<?> nums && isNumberList(nums)) {
                    double[] d = toDoubleArray(nums);
                    if (d.length > 0) points.add(d);
                }
            }
            channels.add(points);
        }
        return channels;
    }

    private static boolean isNumberList(List<?> list) {
        if (list.isEmpty()) return false;
        for (Object o : list) {
            if (!(o instanceof Number)) return false;
        }
        return true;
    }

    private static double[] toDoubleArray(List<?> nums) {
        double[] out = new double[nums.size()];
        for (int i = 0; i < nums.size(); i++) out[i] = ((Number) nums.get(i)).doubleValue();
        return out;
    }

    private static boolean isRampStopMap(Map<?, ?> map) {
        return map.containsKey("pos") && map.containsKey("r")
            && map.containsKey("g") && map.containsKey("b");
    }

    private static RampStop rampStopFromMap(Map<?, ?> map) {
        return new RampStop(
            num(map.get("pos"), 0.0),
            num(map.get("r"), 0.0),
            num(map.get("g"), 0.0),
            num(map.get("b"), 0.0),
            num(map.get("a"), 1.0));
    }

    private static double num(Object o, double def) {
        return o instanceof Number n ? n.doubleValue() : def;
    }
}
