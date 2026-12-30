package com.theorem.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.tools.ToolManager;
import com.theorem.ortho.OrthoBridge;
import org.spongepowered.asm.mixin.Mixin;

/**
 * 正交视图全工具兼容桥：工具 {@code callAction} 直接入口的正交虚拟眼睛作用域。
 * {@code UserAction.call} 作用域已覆盖常规动作；这里再包住 {@code ToolManager.callAction}
 * 以覆盖任何绕过 UserAction 直接调用当前工具动作的 UI/快捷键路径。
 */
@Mixin(value = ToolManager.class, remap = false)
public abstract class AxiomToolManagerScopeMixin {

    @WrapMethod(method = "callAction", remap = false)
    private static UserAction.ActionResult theorem$orthoToolActionScope(UserAction action, Object object,
                                                                        Operation<UserAction.ActionResult> original) {
        OrthoBridge.pushVirtualEye();
        try {
            return original.call(action, object);
        } finally {
            OrthoBridge.popVirtualEye();
        }
    }
}
