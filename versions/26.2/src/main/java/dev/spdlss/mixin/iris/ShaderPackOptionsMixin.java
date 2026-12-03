package dev.spdlss.mixin.iris;

import dev.spdlss.ShaderTweaks;
import net.irisshaders.iris.shaderpack.option.OptionSet;
import net.irisshaders.iris.shaderpack.option.ShaderPackOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Feeds the pack's option values through {@link ShaderTweaks#override} while DLSS is on. */
@Mixin(value = ShaderPackOptions.class, remap = false)
public abstract class ShaderPackOptionsMixin {
    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/shaderpack/option/values/MutableOptionValues;<init>(Lnet/irisshaders/iris/shaderpack/option/OptionSet;Ljava/util/Map;)V"),
            index = 1, require = 0)
    private Map<String, String> spdlss$override(OptionSet set, Map<String, String> user) {
        try {
            Map<String, Boolean> b = new HashMap<>();
            set.getBooleanOptions().forEach((k, v) -> b.put(k, v.getOption().getDefaultValue()));
            Map<String, List<String>> s = new HashMap<>();
            set.getStringOptions().forEach((k, v) -> s.put(k, ShaderTweaks.describe(v.getOption().getDefaultValue(), v.getOption().getAllowedValues())));
            return ShaderTweaks.override(b, s, user);
        } catch (Throwable t) {
            dev.spdlss.SpDlss.LOG.warn("SP-DLSS: shader option override failed", t);
            return user;
        }
    }
}
