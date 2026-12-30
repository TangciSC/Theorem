package com.morescript.tools.assemblage.brush;

import com.morescript.tools.nodegraph.NodeGraphPersistence;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.util.Prediction;

/**
 * 「导出为手持方块」按钮的落地逻辑：把当前节点图变成一件带 NBT 标记的物品交给玩家。
 *
 * <h2>与 BlueprintItem 的分工</h2>
 * 本类只负责**造物品**和**交付给玩家**；物品被右键时怎么放方块由
 * {@link BlueprintItem#tryPlace} 负责。物品 NBT 里存的是**图名**（引用式）而不是图的快照 ——
 * 导出后继续改图，手里的方块跟着变（和实时笔刷引用同一个图文件的语义一致）。
 *
 * <h2>图名 = 文件名（这里最容易静默失效）</h2>
 * 物品里的名字会被 {@code BlueprintItem.tryPlace} 拿去
 * {@code NodeGraphPersistence.loadFromFile(name)}；而**落盘文件名**会被
 * {@code saveToFile} 里的正则清洗（去掉 {@code \ / : * ? " < > |}）。
 * 若把未清洗的名字写进物品，物品就指向一个不存在的文件 —— 右键毫无反应、且没有任何报错。
 * 所以本类统一先 {@link #sanitizeName(String)} 再写物品，并在交付前用 {@code loadFromFile}
 * 复验一次「这个引用真的载得进来」。
 *
 * <h2>背包写入的两种路径</h2>
 * 只改客户端背包（{@code insertStack}）在创造模式下会被服务端的背包同步整格覆盖 ——
 * 表现为"物品一闪就没"。因此创造模式优先走 {@code setStack + clickCreativeStack}
 * （创造模式物品栏用的 C2S 包，已用 javap 确认它只在创造模式下发
 * {@code CreativeInventoryActionC2SPacket}），服务端才会认账。
 */
public final class BlueprintExporter {

    /**
     * 导出物品的外观载体。
     *
     * <p>普通物品即可：方块本体不吃形状（形状由节点的颜色匹配决定），
     * 这里选纸是因为它最像"蓝图"，且不影响原版/Axiom 的右键行为 —— 我们只在
     * {@link BlueprintItem#isBlueprint} 为真时拦截，其它物品一律放行。
     */
    public static final Item GIVE_ITEM = Items.PAPER;

    /** 与 {@code NodeGraphPersistence.saveToFile} 完全一致的非法文件名字符集。 */
    private static final String ILLEGAL_FILE_CHARS = "[\\\\/:*?\"<>|]";

    private BlueprintExporter() {}

    /**
     * 把用户输入的图名清洗成合法文件名（与 {@code NodeGraphPersistence.saveToFile} 同规则：
     * 去非法字符 + trim；空则视为无效）。
     *
     * @return 清洗后的名字；null 或全是非法字符时返回 null
     */
    public static String sanitizeName(String raw) {
        if (raw == null) return null;
        String n = raw.replaceAll(ILLEGAL_FILE_CHARS, "").trim();
        return n.isEmpty() ? null : n;
    }

    /**
     * 造一件引用 {@code graphName} 的「手持方块」物品。
     *
     * @return 带标记的物品；名字非法或写 NBT 失败时返回 {@link ItemStack#EMPTY}
     */
    public static ItemStack create(String graphName) {
        String name = sanitizeName(graphName);
        if (name == null) return ItemStack.EMPTY;
        ItemStack stack = new ItemStack(GIVE_ITEM);
        if (!BlueprintItem.setGraphName(stack, name)) return ItemStack.EMPTY;
        BlueprintItem.setName(stack, name);
        return stack;
    }

    /**
     * 把引用 {@code graphName} 的「手持方块」交给客户端玩家。
     *
     * <p>创造模式：只填空槽（{@code getEmptySlot()} 返回 -1 表示背包已满），先写本地格子
     * 再发创造物品栏包，服务端才会真的持有；绝不覆盖玩家已有物品。
     * 非创造模式：原版没有"客户端向服务端要物品"的协议，只能改本地背包，
     * 背包满时按需求把物品掉在脚下（{@code dropItem}）。
     *
     * @return true = 已交付（放进背包或掉在脚下）；false = 名字非法 / 图文件载不进 / 没有玩家
     */
    public static boolean giveToPlayer(String graphName) {
        String name = sanitizeName(graphName);
        if (name == null) return false;
        // 引用可载入性复验: 名字与文件对不上时宁可报失败, 也不要给出一件右键无反应的物品
        if (NodeGraphPersistence.loadFromFile(name) == null) return false;

        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return false;
        LocalPlayer player = mc.player;
        if (player == null) return false;          // 未进世界: 不 NPE, 由调用方提示失败

        ItemStack stack = create(name);
        if (stack.isEmpty()) return false;
        Inventory inv = player.getInventory();
        if (inv == null) return false;

        // 优先塞**快捷栏**：物品要能被立刻看见并试右键，扔进主背包深处等于"没给"。
        //
        // 注意：不能用 Inventory.getEmptySlot() —— javap 反编译确认它**只扫描主背包**
        // （`for i < main.size()`，main 是 9..35，不含快捷栏 0..8），且主背包满时返回 -1。
        // 上一版依赖它 → 主背包一满就整个跳过创造分支，物品只改了本地、服务端不认。
        int slot = -1;
        for (int i = 0; i < 9; i++) {                 // 快捷栏优先
            if (inv.getItem(i).isEmpty()) { slot = i; break; }
        }
        if (slot < 0) {
            for (int i = 9; i < inv.getContainerSize(); i++) {    // 退回主背包
                if (inv.getItem(i).isEmpty()) { slot = i; break; }
            }
        }

        if (slot >= 0) {
            ItemStack given = stack.copy();
            inv.setItem(slot, given);
            if (slot < 9) inv.setSelectedSlot(slot);   // 拿在手上，用户一眼就能看到
            // 创造模式要发创造物品栏包，服务端才会真的持有本物品；
            // 格子编号按创造协议换算：快捷栏 0..8 → 36..44，主背包 9..35 → 自身编号。
            if (player.isCreative() && mc.gameMode != null && mc.getConnection() != null) {
                try {
                    mc.gameMode.handleCreativeModeItemAdd(given, slot < 9 ? 36 + slot : slot);
                } catch (Throwable ignored) {}
            }
            return true;
        }

        // 背包全满：掉在脚下（insertStack 就地把 stack 消耗到塞满为止）
        inv.add(stack);
        // 26.3：Player.drop(ItemStack, boolean) 已移除，统一走
        // LivingEntity.drop(ItemStack, boolean, Prediction)；客户端预测语义用 PREDICTED。
        if (!stack.isEmpty()) player.drop(stack, false, Prediction.PREDICTED);
        return true;
    }
}
