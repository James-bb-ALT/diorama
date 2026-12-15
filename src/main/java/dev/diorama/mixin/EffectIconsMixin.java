package dev.diorama.mixin;

import dev.diorama.MinimapHud;
import net.minecraft.client.Minecraft;
//? if >=26.2 {
import net.minecraft.client.gui.Hud;
//?} else {
/*import net.minecraft.client.gui.Gui;
*///?}
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Moves the game's status effect icons out of the minimap's way, so the minimap stays put while
 * effects come and go (see {@link MinimapHud#effectIconsShift}). Each icon's place is changed as
 * the game works it out, before it draws anything there, which is how JourneyMap moves them too:
 * nothing else about the drawing changes, so a mod that draws them itself, like Inventory HUD+,
 * or turns the game's off is left alone, and nothing is left to undo if a mod stops the drawing
 * partway. The icon's x and y are the third and fourth whole numbers the method keeps, after the
 * count of each kind, on every version.
 */
//? if >=26.2 {
@Mixin(Hud.class)
//?} else {
/*@Mixin(Gui.class)
*///?}
public abstract class EffectIconsMixin {
	//? if >=26.1 {
	@Inject(method = "extractEffects", at = @At("HEAD"))
	//?} else {
	/*@Inject(method = "renderEffects", at = @At("HEAD"))
	*///?}
	private void diorama$effectIconsStarting(CallbackInfo ci) {
		var window = Minecraft.getInstance().getWindow();
		MinimapHud.effectIconsStarting(window.getGuiScaledWidth(), window.getGuiScaledHeight());
	}

	//? if >=26.1 {
	@ModifyVariable(method = "extractEffects", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/effect/MobEffectInstance;isAmbient()Z"), ordinal = 2)
	//?} else {
	/*@ModifyVariable(method = "renderEffects", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/effect/MobEffectInstance;isAmbient()Z"), ordinal = 2)
	*///?}
	private int diorama$effectIconX(int x) {
		return MinimapHud.effectIconX(x);
	}

	//? if >=26.1 {
	@ModifyVariable(method = "extractEffects", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/effect/MobEffectInstance;isAmbient()Z"), ordinal = 3)
	//?} else {
	/*@ModifyVariable(method = "renderEffects", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/effect/MobEffectInstance;isAmbient()Z"), ordinal = 3)
	*///?}
	private int diorama$effectIconY(int y) {
		return MinimapHud.effectIconY(y);
	}
}
