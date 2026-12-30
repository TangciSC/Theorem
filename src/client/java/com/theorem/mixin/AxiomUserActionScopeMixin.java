package com.theorem.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moulberry.axiom.UserAction;
import com.theorem.ortho.OrthoBridge;
import org.spongepowered.asm.mixin.Mixin;

/**
 * 正交视图全工具兼容桥：Axiom 用户动作的"正交虚拟眼睛"作用域。
 *
 * <p>Axiom 的 LEFT_MOUSE / RIGHT_MOUSE / SCROLL / ENTER / UNDO / REDO 等全部经
 * {@code UserAction.call} 依次派发给工具与编辑器子系统。用 try/finally 包住整个派发链，
 * 使工具 {@code callAction} 内直接使用 {@code player.getEyePosition()} 的地方
 * （Shape/Slope/Stamp 等）获得正交射线起点。
 */
@Mixin(value = UserAction.class, remap = false)
public abstract class AxiomUserActionScopeMixin {

    @WrapMethod(method = "call", remap = false)
    private UserAction.ActionResult theorem$orthoActionScope(Object object, Operation<UserAction.ActionResult> original) {
        OrthoBridge.pushVirtualEye();
        try {
            return original.call(object);
        } finally {
            OrthoBridge.popVirtualEye();
        }
    }
}
