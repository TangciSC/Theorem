package com.morescript.tools.assemblage;

import net.minecraft.core.Direction;

import java.util.ArrayList;
import java.util.List;

/**
 * 组合数学 —— 双蓝图拼接的核心算法(纯逻辑, 不依赖 Minecraft 类, 可独立测试)。
 *
 * 面朝向映射(F_B -> -F_A)分解为 Axiom ChunkedBlockRegion 的 rotate(axis, quarters)
 * 组合序列; 单向节点箭头对齐求解面内旋转(spin, 90° 倍数, 不可解返回 null);
 * 面贴面偏移计算(2x 整数运算避免浮点); 多节点重合检测。
 *
 * 旋转约定: 右手系, 绕正轴方向看顺时针(与 Axiom region 旋转约定一致, 游戏内目测验证)。
 */
public final class ConnectRules {

    // ==================================================================
    // 轻量类型(不依赖 MC)
    // ==================================================================

    /** 6 方向(与 MC Direction 语义一致)。 */
    public enum F {
        UP(0, 1, 0), DOWN(0, -1, 0), NORTH(0, 0, -1), SOUTH(0, 0, 1), WEST(-1, 0, 0), EAST(1, 0, 0);

        public final int dx, dy, dz;
        F(int dx, int dy, int dz) { this.dx = dx; this.dy = dy; this.dz = dz; }

        public F opposite() {
            return switch (this) {
                case UP -> DOWN; case DOWN -> UP;
                case NORTH -> SOUTH; case SOUTH -> NORTH;
                case WEST -> EAST; case EAST -> WEST;
            };
        }
        public static F of(int dx, int dy, int dz) {
            for (F f : values()) if (f.dx == dx && f.dy == dy && f.dz == dz) return f;
            return UP;
        }
        /** 面法线所在轴: 0=X, 1=Y, 2=Z。 */
        public int axis() {
            return switch (this) {
                case EAST, WEST -> 0;
                case UP, DOWN -> 1;
                default -> 2;
            };
        }
    }

    public enum CType { UNDIRECTED, ONE_WAY }

    /** 节点(与 AssemblageNode 对应, 独立于 MC)。 */
    public record CNode(int id, int x, int y, int z, F face, CType type, int rotation) {}

    // ==================================================================
    // 轴对齐旋转(整数向量)
    // ==================================================================

    public static int[] normalOf(F f) { return new int[]{ f.dx, f.dy, f.dz }; }

    /** 绕 axis(0=X,1=Y,2=Z) 旋转 quarters*90°(顺时针, 从正轴方向看)。 */
    public static int[] rotateVec(int[] v, int axis, int quarters) {
        int q = ((quarters % 4) + 4) % 4;
        int[] r = v.clone();
        for (int i = 0; i < q; i++) {
            r = switch (axis) {
                case 0 -> new int[]{ r[0], -r[2], r[1] };   // 绕 X: y'=-z, z'=y
                case 1 -> new int[]{ r[2], r[1], -r[0] };   // 绕 Y: z'=x, x'=-z
                default -> new int[]{ -r[1], r[0], r[2] };  // 绕 Z: x'=-y, y'=x
            };
        }
        return r;
    }

    /** 把法线 nFrom 旋转到 nTo 的轴对齐旋转(枚举搜索, 6 方向间必有解)。
     *  同向时返回恒等 —— 避免"绕法线平行轴的平凡旋转"(法线不变但位置/箭头被旋转)。 */
    public static AxisRot axisRotation(int[] nFrom, int[] nTo) {
        if (nFrom[0] == nTo[0] && nFrom[1] == nTo[1] && nFrom[2] == nTo[2]) {
            return new AxisRot(0, 0);
        }
        for (int axis = 0; axis < 3; axis++) {
            for (int q = 1; q <= 3; q++) {
                int[] r = rotateVec(nFrom, axis, q);
                if (r[0] == nTo[0] && r[1] == nTo[1] && r[2] == nTo[2]) {
                    return new AxisRot(axis, q);
                }
            }
        }
        return new AxisRot(0, 0);
    }

    /** 单步轴对齐旋转。 */
    public record AxisRot(int axis, int quarters) {
        public int[] apply(int[] v) { return rotateVec(v, axis, quarters); }
    }

    /** Axiom region 操作: flip=true 调 region.flip(axis), 否则 region.rotate(axis, quarters)。 */
    public record RegionOp(boolean flip, int axis, int quarters) {}

    /** 绕轴镜像向量(axis 0=X,1=Y,2=Z): 该轴坐标取反。 */
    public static int[] flipVec(int[] v, int axis) {
        int[] r = v.clone();
        r[axis] = -r[axis];
        return r;
    }

    // ==================================================================
    // 轴对齐刚性变换(旋转矩阵 + 整数平移, 支持合成)
    // ==================================================================

    /**
     * 轴对齐刚性变换: 3x3 旋转矩阵(整数) + 整数平移。
     * 用于装配链: 每次合并对 B 部件施加新变换, 合成 = outer.compose(inner)。
     * 旋转约定与 rotateVec / Axiom ChunkedBlockRegion.rotate 一致。
     */
    public record RigidTransform(int m00, int m01, int m02,
                                 int m10, int m11, int m12,
                                 int m20, int m21, int m22,
                                 int tx, int ty, int tz) {

        public static final RigidTransform IDENTITY = new RigidTransform(
            1, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0);

        /** 由单步轴旋转构造(无平移)。 */
        public static RigidTransform rotation(AxisRot r) {
            if (r.quarters() == 0) return IDENTITY;
            // 列向量 = rotateVec 作用后的基向量
            int[] c0 = rotateVec(new int[]{1, 0, 0}, r.axis(), r.quarters());
            int[] c1 = rotateVec(new int[]{0, 1, 0}, r.axis(), r.quarters());
            int[] c2 = rotateVec(new int[]{0, 0, 1}, r.axis(), r.quarters());
            return new RigidTransform(c0[0], c1[0], c2[0],
                                      c0[1], c1[1], c2[1],
                                      c0[2], c1[2], c2[2],
                                      0, 0, 0);
        }

        /** 绕轴镜像矩阵(det=-1): axis 0=X,1=Y,2=Z。绕该轴翻转(该轴坐标取反)。 */
        public static RigidTransform flipMatrix(int axis) {
            return switch (axis) {
                case 0 -> new RigidTransform(-1, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0);
                case 1 -> new RigidTransform(1, 0, 0, 0, -1, 0, 0, 0, 1, 0, 0, 0);
                default -> new RigidTransform(1, 0, 0, 0, 1, 0, 0, 0, -1, 0, 0, 0);
            };
        }

        /** 由放置变换构造(镜像 + 方向旋转 + 面内 spin + 偏移)。应用顺序: 先镜像后旋转。 */
        public static RigidTransform of(PlacementTransform t) {
            RigidTransform r = IDENTITY;
            if (t.flipAxis() >= 0) {
                r = flipMatrix(t.flipAxis()).compose(r);
            }
            for (AxisRot ar : t.regionRotations()) {
                r = rotation(ar).compose(r);
            }
            return new RigidTransform(r.m00, r.m01, r.m02,
                                      r.m10, r.m11, r.m12,
                                      r.m20, r.m21, r.m22,
                                      t.ox(), t.oy(), t.oz());
        }

        /** 应用旋转于向量(无平移)。 */
        public int[] applyVec(int[] v) {
            return new int[]{
                m00 * v[0] + m01 * v[1] + m02 * v[2],
                m10 * v[0] + m11 * v[1] + m12 * v[2],
                m20 * v[0] + m21 * v[1] + m22 * v[2]
            };
        }

        /** 应用完整变换于坐标(旋转 + 平移)。 */
        public int[] applyPos(int[] p) {
            int[] r = applyVec(p);
            return new int[]{ r[0] + tx, r[1] + ty, r[2] + tz };
        }

        /** 合成: this ∘ inner(先 inner 后 this)。 */
        public RigidTransform compose(RigidTransform inner) {
            return new RigidTransform(
                m00 * inner.m00 + m01 * inner.m10 + m02 * inner.m20,
                m00 * inner.m01 + m01 * inner.m11 + m02 * inner.m21,
                m00 * inner.m02 + m01 * inner.m12 + m02 * inner.m22,
                m10 * inner.m00 + m11 * inner.m10 + m12 * inner.m20,
                m10 * inner.m01 + m11 * inner.m11 + m12 * inner.m21,
                m10 * inner.m02 + m11 * inner.m12 + m12 * inner.m22,
                m20 * inner.m00 + m21 * inner.m10 + m22 * inner.m20,
                m20 * inner.m01 + m21 * inner.m11 + m22 * inner.m21,
                m20 * inner.m02 + m21 * inner.m12 + m22 * inner.m22,
                m00 * inner.tx + m01 * inner.ty + m02 * inner.tz + tx,
                m10 * inner.tx + m11 * inner.ty + m12 * inner.tz + ty,
                m20 * inner.tx + m21 * inner.ty + m22 * inner.tz + tz);
        }

        /**
         * 纯旋转分解(仅 det=+1)。注意: 含镜像(det=-1)的变换请用 toRegionOps(),
         * 本方法对 det=-1 返回空列表(翻转会被静默丢弃)。
         */
        public List<AxisRot> toAxisRots() {
            List<AxisRot> rots = decomposeRotation();
            return rots != null ? rots : List.of();
        }

        /** 分解为 Axiom region 操作序列(rotate/flip 混合, det=-1 时含一个 flip)。
         *  返回「应用顺序」: 依序对 region 执行 op 即得该变换。 */
        public List<RegionOp> toRegionOps() {
            List<AxisRot> rots = decomposeRotation();
            if (rots != null) {
                List<RegionOp> ops = new ArrayList<>();
                for (AxisRot r : rots) ops.add(new RegionOp(false, r.axis(), r.quarters()));
                return ops;
            }
            // det=-1: M = R·F(axis) → M·F(axis) = R(纯旋转)。枚举 3 轴。
            for (int axis = 0; axis < 3; axis++) {
                RigidTransform mf = compose(flipMatrix(axis));
                List<AxisRot> r = decomposeRotationOf(mf);
                if (r != null) {
                    List<RegionOp> ops = new ArrayList<>();
                    ops.add(new RegionOp(true, axis, 0));          // 先镜像
                    for (AxisRot rr : r) ops.add(new RegionOp(false, rr.axis(), rr.quarters()));
                    return ops;
                }
            }
            return List.of();
        }

        /** 纯旋转分解(内部共享)。 */
        private List<AxisRot> decomposeRotation() {
            return decomposeRotationOf(this);
        }

        private static List<AxisRot> decomposeRotationOf(RigidTransform m) {
            int[][] perm = { {0,1,2}, {0,2,1}, {1,0,2}, {1,2,0}, {2,0,1}, {2,1,0} };
            for (int[] p : perm) {
                for (int q0 = 0; q0 < 4; q0++) {
                    for (int q1 = 0; q1 < 4; q1++) {
                        for (int q2 = 0; q2 < 4; q2++) {
                            RigidTransform t = IDENTITY;
                            AxisRot a0 = new AxisRot(p[0], q0);
                            AxisRot a1 = new AxisRot(p[1], q1);
                            AxisRot a2 = new AxisRot(p[2], q2);
                            // 组合 = a0 ∘ a1 ∘ a2(应用顺序: a2 先, a0 后)
                            t = rotation(a2).compose(t);
                            t = rotation(a1).compose(t);
                            t = rotation(a0).compose(t);
                            if (t.m00 == m.m00 && t.m01 == m.m01 && t.m02 == m.m02
                                && t.m10 == m.m10 && t.m11 == m.m11 && t.m12 == m.m12
                                && t.m20 == m.m20 && t.m21 == m.m21 && t.m22 == m.m22) {
                                List<AxisRot> list = new ArrayList<>();
                                if (q2 != 0) list.add(a2);   // 应用顺序: 逆序
                                if (q1 != 0) list.add(a1);
                                if (q0 != 0) list.add(a0);
                                return list;
                            }
                        }
                    }
                }
            }
            return null;
        }

        /** 旋转矩阵判定: 是否为纯旋转(det=+1, 列正交)。 */
        public boolean isRotation() {
            return det() == 1;
        }

        /** 行列式(det=±1)。 */
        public int det() {
            return m00 * (m11 * m22 - m12 * m21)
                 - m01 * (m10 * m22 - m12 * m20)
                 + m02 * (m10 * m21 - m11 * m20);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof RigidTransform r
                && r.m00 == m00 && r.m01 == m01 && r.m02 == m02
                && r.m10 == m10 && r.m11 == m11 && r.m12 == m12
                && r.m20 == m20 && r.m21 == m21 && r.m22 == m22
                && r.tx == tx && r.ty == ty && r.tz == tz;
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(m00, m01, m02, m10, m11, m12, m20, m21, m22, tx, ty, tz);
        }
    }

    // ==================================================================
    // 箭头方向
    // ==================================================================

    /** 面内基准切向量(与 Assemblage 渲染一致): 与法线不平行的轴投影到面内。 */
    public static int[] baseTangent(F face) {
        int[] n = { face.dx, face.dy, face.dz };
        int[] axis = Math.abs(n[0]) < 1 ? new int[]{1, 0, 0} : new int[]{0, 0, 1};
        int dot = n[0] * axis[0] + n[1] * axis[1] + n[2] * axis[2];
        int[] t = { axis[0] - n[0] * dot, axis[1] - n[1] * dot, axis[2] - n[2] * dot };
        int len = Math.abs(t[0]) + Math.abs(t[1]) + Math.abs(t[2]);
        if (len == 0) return new int[]{1, 0, 0};
        return new int[]{ t[0] / len, t[1] / len, t[2] / len };
    }

    /** 节点箭头方向(面内, rotation*90°), 整数向量。 */
    public static int[] arrowDir(CNode n) {
        return rotateVec(baseTangent(n.face()), n.face().axis(), n.rotation());
    }

    /** 由面内箭头方向反推 rotation(0-3), 使 arrowDir(face,rotation) 与 arrow 一致。 */
    public static int rotationFromArrow(F face, int[] arrow) {
        int[] base = baseTangent(face);
        int axis = face.axis();
        for (int rot = 0; rot < 4; rot++) {
            int[] r = rotateVec(base, axis, rot);
            if (r[0] == arrow[0] && r[1] == arrow[1] && r[2] == arrow[2]) return rot;
        }
        return 0;
    }

    // ==================================================================
    // 放置变换
    // ==================================================================

    /**
     * 放置变换: 把 B 的原始面 fromFace 转到 faceOut, 面内再旋转 spin*90°,
     * 可选先做镜像(flipAxis: 0=X,1=Y,2=Z; -1=无镜像)。
     * offset 为 B region 原点的世界位置(使 A/B 节点面中心重合, 面贴面)。
     * 完整变换 = 旋转 ∘ 镜像(应用顺序: 先镜像后旋转)。
     */
    public record PlacementTransform(int ox, int oy, int oz, F fromFace, F faceOut, int spin, int flipAxis) {

        /** 兼容无镜像构造。 */
        public PlacementTransform(int ox, int oy, int oz, F fromFace, F faceOut, int spin) {
            this(ox, oy, oz, fromFace, faceOut, spin, -1);
        }

        /** 完整变换(旋转 + 镜像 + 面内旋转), 作用于向量/坐标。应用顺序: 先镜像后旋转。 */
        public int[] apply(int[] v) {
            int[] r = v.clone();
            if (flipAxis >= 0) {
                r = flipVec(r, flipAxis);
            }
            AxisRot dir = axisRotation(normalOf(fromFace), normalOf(faceOut));
            r = rotateVec(r, dir.axis(), dir.quarters());
            if (spin != 0) {
                r = rotateVec(r, faceOut.axis(), spin);
            }
            return r;
        }

        /** 旋转部分(Axiom region rotate 序列, 不包含镜像)。 */
        public List<AxisRot> regionRotations() {
            List<AxisRot> list = new ArrayList<>();
            AxisRot dir = axisRotation(normalOf(fromFace), normalOf(faceOut));
            if (dir.quarters() != 0) list.add(dir);
            if (spin != 0) list.add(new AxisRot(faceOut.axis(), spin));
            return list;
        }
    }

    // ==================================================================
    // 拼接求解
    // ==================================================================

    /** 对齐方法: 纯旋转 / 翻转+旋转 / 自动(旋转优先, 无解才翻转)。 */
    public enum FlipMode { ROTATION, FLIP_ROTATION, AUTO }

    /**
     * 求解: 把 B 的节点面贴合到 A 的节点面(自动模式: 旋转优先)。
     */
    public static PlacementTransform solvePlacement(CNode a, CNode b, boolean needArrow) {
        return solvePlacement(a, b, needArrow, FlipMode.AUTO);
    }

    /**
     * 求解: 把 B 的节点面贴合到 A 的节点面。
     *
     * @param a         A 侧节点(已放置, 无额外旋转)
     * @param b         B 侧节点(待放置)
     * @param needArrow 单向↔单向是否要求箭头对齐(由规则图 arrow_align 节点决定)
     * @param mode      对齐方法: ROTATION 纯旋转; FLIP_ROTATION 镜像+旋转;
     *                  AUTO 先旋转解, 无解时枚举 3 镜像轴(翻转轴自动最优)
     * @return 变换(含 offset 与 flipAxis); 无法对齐时返回 null
     */
    public static PlacementTransform solvePlacement(CNode a, CNode b, boolean needArrow, FlipMode mode) {
        if (mode == FlipMode.FLIP_ROTATION) {
            // 强制翻转: 直接枚举镜像轴求解(不返回旋转解)
            for (int axis = 0; axis < 3; axis++) {
                CNode bm = mirrorNode(b, axis);
                PlacementTransform tf = solvePlacementRot(a, bm, needArrow);
                if (tf != null) {
                    return new PlacementTransform(tf.ox(), tf.oy(), tf.oz(),
                        bm.face(), tf.faceOut(), tf.spin(), axis);
                }
            }
            return null;
        }
        PlacementTransform rot = solvePlacementRot(a, b, needArrow);
        if (rot != null || mode == FlipMode.ROTATION) return rot;
        // AUTO: 旋转解失败, 枚举 3 镜像轴兜底
        for (int axis = 0; axis < 3; axis++) {
            CNode bm = mirrorNode(b, axis);
            PlacementTransform tf = solvePlacementRot(a, bm, needArrow);
            if (tf != null) {
                return new PlacementTransform(tf.ox(), tf.oy(), tf.oz(),
                    bm.face(), tf.faceOut(), tf.spin(), axis);
            }
        }
        return null;
    }

    /** 纯旋转求解(现有逻辑)。 */
    private static PlacementTransform solvePlacementRot(CNode a, CNode b, boolean needArrow) {
        int[] nA = normalOf(a.face());
        F targetF = F.of(-nA[0], -nA[1], -nA[2]);

        // 1. 方向旋转: b.face -> targetF(始终可解)
        AxisRot dir = axisRotation(normalOf(b.face()), normalOf(targetF));

        // 2. 箭头对齐(单向↔单向且开启): 求面内 spin
        int spin = 0;
        if (needArrow && a.type == CType.ONE_WAY && b.type == CType.ONE_WAY) {
            int[] arrowA = arrowDir(a);                       // A 箭头(世界, A 无旋转)
            int[] arrowBRot = dir.apply(arrowDir(b));         // B 箭头经方向旋转
            spin = solveSpin(arrowBRot, arrowA, targetF);
            if (spin < 0) return null;                        // 夹角非 90° 倍数, 无法对齐
        }

        // 3. offset: 面贴面(2x 整数运算)
        // 面中心(2x) = 2*块坐标 + 1 + 法线。
        // 注意: region 旋转是块置换语义(块坐标 R(p), 块内 +1 偏移不旋转),
        //       故旋转后的面中心 = 2R(p) + 1 + R(n) —— 不能整体旋转 2x 面中心(R(2p+1+n) 会多转 R(1))。
        int[] bp = rotateVec(new int[]{ b.x(), b.y(), b.z() }, dir.axis(), dir.quarters());
        int[] bn = rotateVec(normalOf(b.face()), dir.axis(), dir.quarters());
        if (spin != 0) {
            bp = rotateVec(bp, targetF.axis(), spin);
            bn = rotateVec(bn, targetF.axis(), spin);
        }
        int[] bFC2t = { 2 * bp[0] + 1 + bn[0], 2 * bp[1] + 1 + bn[1], 2 * bp[2] + 1 + bn[2] };
        int[] aFC2 = { 2 * a.x() + 1 + nA[0], 2 * a.y() + 1 + nA[1], 2 * a.z() + 1 + nA[2] };
        // offset(2x): aFC2 - bFC2t, 须为偶数
        int[] off2 = { aFC2[0] - bFC2t[0], aFC2[1] - bFC2t[1], aFC2[2] - bFC2t[2] };
        if ((off2[0] & 1) != 0 || (off2[1] & 1) != 0 || (off2[2] & 1) != 0) {
            return null;
        }
        return new PlacementTransform(off2[0] / 2, off2[1] / 2, off2[2] / 2, b.face(), targetF, spin);
    }

    /** 求解面内 spin(0-3): 把 from 绕 targetFace 轴旋转到 to; 不可解返回 -1。 */
    private static int solveSpin(int[] from, int[] to, F targetFace) {
        for (int spin = 0; spin < 4; spin++) {
            int[] r = rotateVec(from, targetFace.axis(), spin);
            if (r[0] == to[0] && r[1] == to[1] && r[2] == to[2]) return spin;
        }
        return -1;
    }

    /** 镜像节点: 位置/面法线/箭头全部绕 axis 镜像(箭头随镜像, 保持相对关系)。
     *  面内 rotation 用标准基准反推(4 向全试对 det=±1 均有效)。 */
    public static CNode mirrorNode(CNode n, int axis) {
        int[] p = flipVec(new int[]{ n.x(), n.y(), n.z() }, axis);
        int[] nm = flipVec(normalOf(n.face()), axis);
        int[] ar = flipVec(arrowDir(n), axis);
        F nf = F.of(nm[0], nm[1], nm[2]);
        int spin = rotationFromArrow(nf, ar);
        return new CNode(n.id(), p[0], p[1], p[2], nf, n.type(), spin);
    }

    /**
     * 基准跟随反推面内 rotation: 在变换后的基准切线 base 上, 找 spin 使
     * rotateVec(base, axis, spin) == arrow。对 det=±1 变换统一成立
     * (镜像下基准与标准基准差一个镜像, 4 向遍历仍可匹配)。
     */
    public static int solveSpinFor(int[] base, int[] arrow, int axis) {
        for (int spin = 0; spin < 4; spin++) {
            int[] r = rotateVec(base, axis, spin);
            if (r[0] == arrow[0] && r[1] == arrow[1] && r[2] == arrow[2]) return spin;
        }
        return 0;
    }

    // ==================================================================
    // 多节点重合检测
    // ==================================================================

    /** B 变换后, B 的其他节点与 A 节点集合重合的数量(不含拼接对)。 */
    public static int countExtraMatches(List<CNode> aNodes, List<CNode> bNodes,
                                        CNode a, CNode b, PlacementTransform t) {
        int count = 0;
        for (CNode bn : bNodes) {
            if (bn.id() == b.id()) continue;
            int[] bp = t.apply(new int[]{ bn.x(), bn.y(), bn.z() });
            int px = bp[0] + t.ox(), py = bp[1] + t.oy(), pz = bp[2] + t.oz();
            for (CNode an : aNodes) {
                if (an.id() == a.id()) continue;
                if (an.x() == px && an.y() == py && an.z() == pz) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    private ConnectRules() {}
}
