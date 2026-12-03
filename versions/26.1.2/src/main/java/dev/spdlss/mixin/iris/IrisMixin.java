package dev.spdlss.mixin.iris;

import dev.spdlss.ShaderTweaks;
import net.irisshaders.iris.Iris;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.Properties;

/** Keeps SP-DLSS's temporary overrides out of the pack's saved option file. */
@Mixin(value = Iris.class, remap = false)
public abstract class IrisMixin {
    @ModifyArg(method = "loadExternalShaderpack", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/Iris;tryUpdateConfigPropertiesFile(Ljava/nio/file/Path;Ljava/util/Properties;)V"),
            index = 1, require = 0)
    private static Properties spdlss$keepUserValues(Properties p) {
        return ShaderTweaks.filterSaved(p);
    }
}
