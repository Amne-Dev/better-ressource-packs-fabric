package amdev.brp.mixin;

import amdev.brp.client.ModrinthPackBrowserScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.packs.PackSelectionScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PackSelectionScreen.class)
public abstract class PackSelectionScreenMixin extends Screen {
    protected PackSelectionScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"), require = 0)
    private void brp$addModrinthButton(CallbackInfo ci) {
        Component label = Component.translatable("screen.better-ressource-packs.modrinth.open_browser");
        int preferredWidth = this.font.width(label) + 20;
        int width = Math.max(110, Math.min(preferredWidth, this.width - 16));
        int x = Math.max(8, this.width - width - 8);
        int y = Math.max(8, this.height - 28);

        this.addRenderableWidget(
            Button.builder(
                    label,
                    button -> {
                        Minecraft client = Minecraft.getInstance();
                        client.setScreen(new ModrinthPackBrowserScreen(this, () -> {}));
                    }
                )
                .bounds(x, y, width, 20)
                .build()
        );
    }
}
