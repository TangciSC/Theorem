package com.theorem.physics;

import com.github.quickhull3d.Point3d;

import java.util.HashSet;
import java.util.Set;

/**
 * 一个形状转换来的刚体定义：初始位姿/速度、碰撞体、材质和可视化网格。
 *
 * <p>碰撞体可以是解析球体、单个 OBB，或复合体（局部 OBB/解析球，凸实心形状为凸包）；
 * 渲染仍使用形状的完整局部线框。局部面用于把某一时刻的完整姿态体素化到世界。
 * 字段在构造时做防御性拷贝，之后作为场景的只读定义使用。
 */
public final class RigidBodySpec {
    public static final int COLLIDER_OBB = 0;
    public static final int COLLIDER_SPHERE = 1;
    public static final int COLLIDER_COMPOUND = 2;

    public final float[] position;
    public final float[] orientation;
    public final float[] halfExtents;
    public final float[] initialLinearVelocity;
    public final float[] initialAngularVelocity;
    public final float mass;
    public final float restitution;
    public final float friction;
    /** 以质心为原点、未旋转的局部线框顶点。 */
    public final Point3d[] localVertices;
    /** 局部线框面（索引指向 localVertices，含空心内壳）。 */
    public final int[][] localFaces;
    public final Set<Long> edges;
    public final float[] color;
    public final int colliderType;
    /**
     * 复合碰撞体的局部部件（变长记录拼接，格式见 {@link ColliderParts}）：
     * 固定 7-float 头的 OBB（0）/解析球（1），或独占刚体区间的凸包（2）。
     */
    public final float[] collisionParts;
    public final boolean isStatic;

    public RigidBodySpec(
        float[] position,
        float[] orientation,
        float[] halfExtents,
        float[] initialLinearVelocity,
        float[] initialAngularVelocity,
        float mass,
        float restitution,
        float friction,
        Point3d[] localVertices,
        int[][] localFaces,
        Set<Long> edges,
        float[] color,
        int colliderType,
        float[] collisionParts,
        boolean isStatic
    ) {
        requireLength(position, 3, "position");
        requireLength(orientation, 4, "orientation");
        requireLength(halfExtents, 3, "halfExtents");
        requireLength(initialLinearVelocity, 3, "initialLinearVelocity");
        requireLength(initialAngularVelocity, 3, "initialAngularVelocity");
        requireLength(color, 3, "color");
        this.position = position.clone();
        this.orientation = PhysicsMath.normalize(orientation);
        this.halfExtents = halfExtents.clone();
        this.initialLinearVelocity = initialLinearVelocity.clone();
        this.initialAngularVelocity = initialAngularVelocity.clone();
        this.mass = mass;
        this.restitution = restitution;
        this.friction = friction;
        this.localVertices = localVertices.clone();
        this.localFaces = cloneFaces(localFaces);
        this.edges = Set.copyOf(new HashSet<>(edges));
        this.color = color.clone();
        if (colliderType < COLLIDER_OBB || colliderType > COLLIDER_COMPOUND) {
            throw new IllegalArgumentException("未知碰撞体类型: " + colliderType);
        }
        this.colliderType = colliderType;
        if (collisionParts == null) collisionParts = new float[0];
        ColliderParts.validate(collisionParts);
        if (ColliderParts.count(collisionParts) > 1 && ColliderParts.containsHull(collisionParts)) {
            throw new IllegalArgumentException("凸包碰撞体必须是该刚体唯一的碰撞部件");
        }
        if (colliderType == COLLIDER_COMPOUND && collisionParts.length == 0) {
            throw new IllegalArgumentException("复合碰撞体至少需要一个碰撞部件");
        }
        this.collisionParts = colliderType == COLLIDER_COMPOUND
            ? collisionParts.clone() : new float[0];
        this.isStatic = isStatic;
    }

    private static int[][] cloneFaces(int[][] faces) {
        int[][] copy = new int[faces.length][];
        for (int i = 0; i < faces.length; i++) {
            copy[i] = faces[i].clone();
        }
        return copy;
    }

    private static void requireLength(float[] values, int expected, String name) {
        if (values == null || values.length != expected) {
            throw new IllegalArgumentException(name + " 必须包含 " + expected + " 个 float");
        }
    }
}
