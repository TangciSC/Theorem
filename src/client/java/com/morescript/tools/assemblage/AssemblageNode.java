package com.morescript.tools.assemblage;

import net.minecraft.core.Direction;

/**
 * 组合装配的交互面节点。
 *
 * @param id       蓝图内自增编号(1 起,持久化后保持不变)
 * @param x/y/z    蓝图本地方块坐标(与 ChunkedBlockRegion 坐标系一致)
 * @param face     交互面法向(节点位于该方块 face 朝外的表面上,专用于放置对齐)
 * @param type     节点类型:
 *                 UNDIRECTED 无向 — 贴合时不考虑方向,面直接贴合;
 *                 ONE_WAY    单向 — 贴合时需保持箭头方向一致
 * @param rotation 箭头方向: 在节点所在面平面内,绕面法向旋转 rotation*90°(0~3)。
 *                 仅单向节点有视觉效果; 无向节点忽略。
 */
public record AssemblageNode(int id, int x, int y, int z, Direction face, NodeType type, int rotation) {

    /** 兼容旧数据: 无旋转信息时默认 0。 */
    public AssemblageNode(int id, int x, int y, int z, Direction face, NodeType type) {
        this(id, x, y, z, face, type, 0);
    }

    public enum NodeType {
        UNDIRECTED,
        ONE_WAY
    }
}
