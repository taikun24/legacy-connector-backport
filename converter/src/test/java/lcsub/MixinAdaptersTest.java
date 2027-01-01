package lcsub;

import static org.junit.Assert.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class MixinAdaptersTest {
    private static final String PACKAGE = "org.kylebeep.legacyconnector.mixin.";
    private static final String MIXIN = PACKAGE + "CameraHook1122r8AMixin";
    private static final Path TABLE = Path.of("../port/rules/mixin-adapters.txt");
    private static final String OPERATION = "com.llamalad7.mixinextras.injector.wrapoperation.Operation";
    private static final String WRAP = "com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation";
    private static final String AT = "org.spongepowered.asm.mixin.injection.At";
    private static final String INPUT = """
            package org.kylebeep.legacyconnector.mixin;
            import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
            import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
            import com.llamalad7.mixinextras.sugar.Local;
            import net.minecraft.client.Camera;
            import net.minecraft.world.entity.Entity;
            import org.spongepowered.asm.mixin.Mixin;
            import org.spongepowered.asm.mixin.injection.At;
            @Mixin(Camera.class)
            public abstract class CameraHook1122r8AMixin {
                @WrapOperation(method = "setup", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;move(FFF)V", ordinal = 0), require = 0)
                private void legacyconnector$coremodCameraOffset(Camera camera, float zoom, float dy, float dx, Operation<Void> original,
                        @Local(argsOnly = true) Entity entity, @Local(argsOnly = true, ordinal = 1) boolean mirrored, @Local(argsOnly = true) float partialTick) {
                    float[] move = CoremodSitesR8A1122.cameraMove(entity, partialTick, mirrored, zoom, dy, dx);
                    if (move != null) {
                        original.call(camera, move[0], move[1], move[2]);
                        return;
                    }
                    original.call(camera, zoom, dy, dx);
                }
                private void anotherHandler(Camera camera, float zoom, float dy, float dx, Operation<Void> original) {
                    original.call(camera, zoom, dy, dx);
                }
            }
            """;

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path src;
    private MixinAdapters adapters;

    @Before
    public void upstreamTypes() throws IOException {
        src = tmp.newFolder().toPath();
        adapters = MixinAdapters.read(TABLE);
        stub("net.minecraft.client.Camera", "class Camera {}");
        stub("net.minecraft.client.OtherCamera", "class OtherCamera {}");
        stub("net.minecraft.world.entity.Entity", "class Entity {}");
        stub("org.spongepowered.asm.mixin.Mixin", "@interface Mixin { Class<?>[] value(); }");
        stub(AT, "@interface At { String value(); String target() default \"\"; int ordinal() default -1; }");
        stub(WRAP, "@interface WrapOperation { String method(); " + AT + " at(); int require(); }");
        stub(OPERATION, "interface Operation<R> { R call(Object... args); }");
        stub("com.llamalad7.mixinextras.sugar.Local", "@interface Local { boolean argsOnly(); int ordinal() default 0; }");
        stub("org.kylebeep.legacyconnector.mixin.CoremodSitesR8A1122",
                "class CoremodSitesR8A1122 { public static float[] cameraMove(net.minecraft.world.entity.Entity e, float f, boolean b, float x, float y, float z) { return null; } }");
        String injection = "org.spongepowered.asm.mixin.injection.";
        String extras = "com.llamalad7.mixinextras.injector.";
        String at = "String method(); " + AT + " at(); int require(); ";
        stub(injection + "ModifyArg", "@interface ModifyArg { " + at + "}");
        stub(injection + "ModifyVariable", "@interface ModifyVariable { " + at + "boolean argsOnly(); }");
        stub(injection + "Inject", "@interface Inject { " + at + "boolean cancellable() default false; }");
        stub(injection + "callback.CallbackInfoReturnable", "class CallbackInfoReturnable<T> { public void setReturnValue(T value) {} }");
        stub(extras + "ModifyReturnValue", "@interface ModifyReturnValue { " + at + "}");
        stub(extras + "wrapmethod.WrapMethod", "@interface WrapMethod { String method(); int require(); }");
        stub("javax.annotation.Nullable", "@interface Nullable {}");
        stub("net.minecraft.core.Holder", "class Holder<T> { public static <T> Holder<T> direct(T value) { return null; } }");
        stub("net.minecraft.world.entity.LivingEntity", "class LivingEntity { public boolean hasEffect(Object effect) { return false; } }");
        stub("net.minecraft.world.level.block.SkullBlock", "class SkullBlock { public interface Type {} }");
        stub("net.minecraft.world.item.component.ResolvableProfile",
                "class ResolvableProfile { public com.mojang.authlib.GameProfile gameProfile() { return null; } }");
        for (String name : """
                com.mojang.authlib.GameProfile
                net.minecraft.network.chat.Component
                net.minecraft.world.item.enchantment.Enchantment
                net.minecraft.world.item.enchantment.EnchantmentHelper
                net.minecraft.world.item.ItemStack
                net.minecraft.world.level.Level
                net.minecraft.world.level.storage.loot.LootContext
                net.minecraft.world.level.storage.loot.functions.ApplyBonusCount
                net.minecraft.world.entity.player.Player
                net.minecraft.world.inventory.AbstractContainerMenu
                net.minecraft.world.inventory.CraftingContainer
                net.minecraft.world.inventory.CraftingMenu
                net.minecraft.world.inventory.ResultContainer
                net.minecraft.world.item.crafting.CraftingRecipe
                net.minecraft.client.player.LocalPlayer
                net.minecraft.client.renderer.LightTexture
                net.minecraft.client.renderer.RenderType
                net.minecraft.client.renderer.blockentity.SkullBlockRenderer
                net.minecraft.world.effect.MobEffect
                """.lines().toList()) stub(name, "class " + name.substring(name.lastIndexOf('.') + 1) + " {}");
        stub("net.minecraft.world.item.crafting.RecipeHolder", "class RecipeHolder<T> {}");
        stub("net.minecraft.world.effect.MobEffects", "class MobEffects { public static final MobEffect NIGHT_VISION = null; }");
        stub("dev.modding.legacyconnector.host.Holders", """
                class Holders {
                    public static net.minecraft.core.Holder<net.minecraft.world.item.enchantment.Enchantment> enchantment(
                            net.minecraft.world.item.enchantment.Enchantment e) { return null; }
                }
                """);
    }

    @Test
    public void widensHandlerButNotSiblingAndBoxesDoublesForOperation() throws IOException {
        String changed = rewrite(MIXIN, INPUT.replace("float dx, Operation", "float dx, /* keep */ Operation"));
        assertTrue(changed.contains("Camera;move(DDD)V"));
        assertTrue(changed.contains("Camera camera, double zoom, double dy, double dx, /* keep */ Operation<Void> original"));
        assertTrue(changed.contains("cameraMove(entity, partialTick, mirrored, (float) zoom, (float) dy, (float) dx)"));
        assertTrue(changed.contains("original.call(camera, (double) move[0], (double) move[1], (double) move[2])"));
        assertTrue(changed.contains("private void anotherHandler(Camera camera, float zoom, float dy, float dx, /* keep */ Operation<Void> original)"));
        String input = INPUT.replace("float dx, Operation", "float dx, /* keep */ Operation");
        String expected = input.replace("Camera;move(FFF)V", "Camera;move(DDD)V")
                .replace("legacyconnector$coremodCameraOffset(Camera camera, float zoom, float dy, float dx",
                        "legacyconnector$coremodCameraOffset(Camera camera, double zoom, double dy, double dx")
                .replace("cameraMove(entity, partialTick, mirrored, zoom, dy, dx)",
                        "cameraMove(entity, partialTick, mirrored, (float) zoom, (float) dy, (float) dx)")
                .replace("original.call(camera, move[0], move[1], move[2])",
                        "original.call(camera, (double) move[0], (double) move[1], (double) move[2])");
        assertEquals(expected, changed);
    }

    @Test
    public void ignoresDifferentMixinOwnerOrInjectorShape() throws IOException {
        String unrelated = INPUT.replace("CameraHook1122r8AMixin", "UnrelatedMixin");
        assertEquals(unrelated, rewrite(MIXIN.replace("CameraHook1122r8AMixin", "UnrelatedMixin"), unrelated));
        untouched(INPUT.replace("@Mixin(Camera.class)", "@Mixin(net.minecraft.client.OtherCamera.class)"));
        untouched(INPUT.replace("move(FFF)V", "move(FFD)V"));
        untouched(INPUT.replace("ordinal = 0", "ordinal = 1"));
        untouched(INPUT.replace("method = \"setup\"", "method = \"tick\""));
    }

    @Test
    public void ignoresDifferentHandlerOrOperationShape() throws IOException {
        untouched(INPUT.replace("legacyconnector$coremodCameraOffset", "legacyconnector$otherCameraOffset"));
        untouched(INPUT.replace("Operation<Void>", "Operation<Integer>"));
        untouched(INPUT.replace("original.call(camera, move[0], move[1], move[2])", "original.call(camera, move[0], move[2], move[1])"));
        untouched(INPUT.replace("original.call(camera, move[0], move[1], move[2]);", "original.call(camera, move[0], move[1], move[2]); original.call(camera, zoom, dy, dx);"));
        untouched(INPUT.replace("float[] move", "float unexpected = zoom; float[] move"));
        stub("org.kylebeep.legacyconnector.mixin.Operation", "interface Operation<R> { R call(Object... args); }");
        untouched(INPUT.replace("import " + OPERATION + ";", ""));
    }

    @Test
    public void cameraLegacyOverride() throws IOException {
        stub(PACKAGE + "LegacyRendererOverrides", "class LegacyRendererOverrides { static float thirdPersonDistance(float f) { return f; } }");
        fixture("CameraLegacyOverrideMixin1710", "net.minecraft.client.Camera", """
                import org.spongepowered.asm.mixin.injection.ModifyArg;
                """, """
                    @ModifyArg(method = "setup", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getMaxZoom(F)F"), require = 0)
                    private float legacyconnector$thirdPersonDistance(float normal) {
                        return LegacyRendererOverrides.thirdPersonDistance(normal);
                    }
                """, """
                    @ModifyArg(method = "setup", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;getMaxZoom(D)D"), require = 0)
                    private double legacyconnector$thirdPersonDistance(double normal) {
                        return LegacyRendererOverrides.thirdPersonDistance((float) normal);
                    }
                """);
    }

    @Test
    public void cameraZoom() throws IOException {
        stub(PACKAGE + "CoremodSites1122", """
                class CoremodSites1122 {
                    static final CoremodSites1122 CAMERA_ZOOM = new CoremodSites1122();
                    boolean listed() { return true; }
                    static float cameraZoom(float f) { return f; }
                }
                """);
        fixture("CameraZoomHookMixin", "net.minecraft.client.Camera", """
                import org.spongepowered.asm.mixin.injection.ModifyVariable;
                """, """
                    @ModifyVariable(method = "getMaxZoom", at = @At("HEAD"), argsOnly = true, require = 0)
                    private float legacyconnector$coremodCameraZoom(float distance) {
                        return CoremodSites1122.CAMERA_ZOOM.listed() ? CoremodSites1122.cameraZoom(distance) : distance;
                    }
                """, """
                    @ModifyVariable(method = "getMaxZoom(D)D", at = @At("HEAD"), argsOnly = true, require = 0)
                    private double legacyconnector$coremodCameraZoom(double distance) {
                        return CoremodSites1122.CAMERA_ZOOM.listed() ? CoremodSites1122.cameraZoom((float) distance) : distance;
                    }
                """);
    }

    @Test
    public void enchantmentLevel() throws IOException {
        enchantLevelStub();
        fixture("EnchantLevelHookMixin", "net.minecraft.world.item.enchantment.EnchantmentHelper", """
                import com.llamalad7.mixinextras.injector.ModifyReturnValue;
                import net.minecraft.core.Holder;
                import net.minecraft.world.item.enchantment.Enchantment;
                import net.minecraft.world.entity.LivingEntity;
                """, """
                    @ModifyReturnValue(method = "getEnchantmentLevel(Lnet/minecraft/core/Holder;Lnet/minecraft/world/entity/LivingEntity;)I", at = @At("RETURN"), require = 0)
                    private static int legacyconnector$coremodLevel(int level, Holder<Enchantment> enchantment, LivingEntity entity) {
                        return CoremodSitesWorld.enchantLevel(enchantment, entity, level);
                    }
                """, """
                    @ModifyReturnValue(method = "getEnchantmentLevel(Lnet/minecraft/world/item/enchantment/Enchantment;Lnet/minecraft/world/entity/LivingEntity;)I", at = @At("RETURN"), require = 0)
                    private static int legacyconnector$coremodLevel(int level, Enchantment enchantment, LivingEntity entity) {
                        return CoremodSitesWorld.enchantLevel(net.minecraft.core.Holder.direct(enchantment), entity, level);
                    }
                """, "import net.minecraft.core.Holder;\n");
    }

    @Test
    public void enchantmentGameName() throws IOException {
        enchantmentName("EnchantmentGame1122Mixin", "legacyconnector$coremodEnchantmentName");
    }

    @Test
    public void enchantmentLegacyName() throws IOException {
        enchantmentName("EnchantmentNames1710Mixin", "legacyconnector$legacyEnchantmentName");
    }

    private void enchantmentName(String mixin, String handler) throws IOException {
        fixture(mixin, "net.minecraft.world.item.enchantment.Enchantment", """
                import net.minecraft.core.Holder;
                import net.minecraft.network.chat.Component;
                import org.spongepowered.asm.mixin.injection.Inject;
                import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
                """, """
                    @Inject(method = "getFullname", at = @At("HEAD"), cancellable = true, require = 0)
                    private static void %s(Holder<Enchantment> enchantment, int level, CallbackInfoReturnable<Component> cir) {
                        cir.setReturnValue(name(enchantment, level));
                    }
                    private static Component name(net.minecraft.core.Holder<Enchantment> enchantment, int level) { return null; }
                """.formatted(handler), """
                    @Inject(method = "getFullname(I)Lnet/minecraft/network/chat/Component;", at = @At("HEAD"), cancellable = true, require = 0)
                    private void %s(int level, CallbackInfoReturnable<Component> cir) {
                        net.minecraft.core.Holder<Enchantment> enchantment = dev.modding.legacyconnector.host.Holders.enchantment((Enchantment) (Object) this);
                        cir.setReturnValue(name(enchantment, level));
                    }
                    private static Component name(net.minecraft.core.Holder<Enchantment> enchantment, int level) { return null; }
                """.formatted(handler), "import net.minecraft.core.Holder;\n");
    }

    @Test
    public void fortuneLoot() throws IOException {
        enchantLevelStub();
        stub("net.minecraft.world.level.storage.loot.LootContext", "class LootContext { public Object getParamOrNull(Object key) { return null; } }");
        stub(PACKAGE + "LootContextParams", "class LootContextParams { static final Object THIS_ENTITY = new Object(); }");
        fixture("FortuneLootHookMixin", "net.minecraft.world.level.storage.loot.functions.ApplyBonusCount", """
                import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
                import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
                import net.minecraft.core.Holder;
                import net.minecraft.world.item.enchantment.Enchantment;
                import net.minecraft.world.item.ItemStack;
                import net.minecraft.world.level.storage.loot.LootContext;
                """, """
                    @WrapOperation(method = "run", at = @At(value = "INVOKE",
                            target = "Lnet/minecraft/world/item/enchantment/EnchantmentHelper;getItemEnchantmentLevel(Lnet/minecraft/core/Holder;Lnet/minecraft/world/item/ItemStack;)I"), require = 0)
                    private int legacyconnector$coremodFortune(Holder<Enchantment> enchantment, ItemStack tool, Operation<Integer> original, ItemStack stack, LootContext context) {
                        int level = original.call(enchantment, tool);
                        return CoremodSitesWorld.enchantLevel(enchantment, context.getParamOrNull(LootContextParams.THIS_ENTITY), level);
                    }
                """, """
                    @WrapOperation(method = "run", at = @At(value = "INVOKE",
                            target = "Lnet/minecraft/world/item/enchantment/EnchantmentHelper;getItemEnchantmentLevel(Lnet/minecraft/world/item/enchantment/Enchantment;Lnet/minecraft/world/item/ItemStack;)I"), require = 0)
                    private int legacyconnector$coremodFortune(Enchantment enchantment, ItemStack tool, Operation<Integer> original, ItemStack stack, LootContext context) {
                        int level = original.call(enchantment, tool);
                        return CoremodSitesWorld.enchantLevel(net.minecraft.core.Holder.direct(enchantment), context.getParamOrNull(LootContextParams.THIS_ENTITY), level);
                    }
                """, "import net.minecraft.core.Holder;\n");
    }

    @Test
    public void craftingGridDropsRecipeFromBothOperationCalls() throws IOException {
        fixture("CraftingGridHookMixin", "net.minecraft.world.inventory.CraftingMenu", """
                import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
                import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
                import net.minecraft.world.inventory.AbstractContainerMenu;
                import net.minecraft.world.inventory.CraftingContainer;
                import net.minecraft.world.inventory.ResultContainer;
                import net.minecraft.world.item.crafting.RecipeHolder;
                import net.minecraft.world.item.crafting.CraftingRecipe;
                import net.minecraft.world.level.Level;
                import net.minecraft.world.entity.player.Player;
                """, """
                    @WrapMethod(method = "slotChangedCraftingGrid", require = 0)
                    private static void legacyconnector$coremodCraftingGrid(AbstractContainerMenu menu, Level level, Player player, CraftingContainer grid, ResultContainer result,
                            RecipeHolder<CraftingRecipe> recipe, Operation<Void> original) {
                        if (player == null) {
                            original.call(menu, level, player, grid, result, recipe);
                            return;
                        }
                        original.call(menu, level, player, grid, result, recipe);
                    }
                """, """
                    @WrapMethod(method = "slotChangedCraftingGrid(Lnet/minecraft/world/inventory/AbstractContainerMenu;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/inventory/CraftingContainer;Lnet/minecraft/world/inventory/ResultContainer;)V", require = 0)
                    private static void legacyconnector$coremodCraftingGrid(AbstractContainerMenu menu, Level level, Player player, CraftingContainer grid, ResultContainer result,
                            Operation<Void> original) {
                        if (player == null) {
                            original.call(menu, level, player, grid, result);
                            return;
                        }
                        original.call(menu, level, player, grid, result);
                    }
                """, "import net.minecraft.world.item.crafting.RecipeHolder;\n", "import net.minecraft.world.item.crafting.CraftingRecipe;\n");
    }

    @Test
    public void nightVisionActive() throws IOException {
        fixture("LightTextureNightVisionHookMixin", "net.minecraft.client.renderer.LightTexture", """
                import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
                import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
                import net.minecraft.client.player.LocalPlayer;
                import net.minecraft.core.Holder;
                import net.minecraft.world.effect.MobEffect;
                import net.minecraft.world.effect.MobEffects;
                """, """
                    @WrapOperation(method = "updateLightTexture", at = @At(value = "INVOKE",
                            target = "Lnet/minecraft/client/player/LocalPlayer;hasEffect(Lnet/minecraft/core/Holder;)Z"), require = 0)
                    private boolean legacyconnector$coremodNightVision(LocalPlayer player, Holder<MobEffect> effect, Operation<Boolean> original) {
                        boolean has = original.call(player, effect);
                        return has && effect.equals(MobEffects.NIGHT_VISION);
                    }
                """, """
                    @WrapOperation(method = "updateLightTexture", at = @At(value = "INVOKE",
                            target = "Lnet/minecraft/client/player/LocalPlayer;hasEffect(Lnet/minecraft/world/effect/MobEffect;)Z"), require = 0)
                    private boolean legacyconnector$coremodNightVision(LocalPlayer player, MobEffect effect, Operation<Boolean> original) {
                        boolean has = original.call(player, effect);
                        return has && effect == net.minecraft.world.effect.MobEffects.NIGHT_VISION;
                    }
                """, "import net.minecraft.core.Holder;\n", "import net.minecraft.world.effect.MobEffects;\n");
    }

    @Test
    public void nightVisionAmount() throws IOException {
        fixture("LightTextureNightVisionHookMixin", "net.minecraft.client.renderer.LightTexture", """
                import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
                import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
                import net.minecraft.world.effect.MobEffects;
                import net.minecraft.world.entity.LivingEntity;
                """, """
                    @WrapOperation(method = "updateLightTexture", at = @At(value = "INVOKE",
                            target = "Lnet/minecraft/client/renderer/GameRenderer;getNightVisionScale(Lnet/minecraft/world/entity/LivingEntity;F)F"), require = 0)
                    private float legacyconnector$coremodNightVisionAmount(LivingEntity entity, float partialTick, Operation<Float> original) {
                        boolean counts = entity.hasEffect(MobEffects.NIGHT_VISION);
                        return counts ? original.call(entity, partialTick) : 0.0F;
                    }
                """, """
                    @WrapOperation(method = "updateLightTexture", at = @At(value = "INVOKE",
                            target = "Lnet/minecraft/client/renderer/GameRenderer;getNightVisionScale(Lnet/minecraft/world/entity/LivingEntity;F)F"), require = 0)
                    private float legacyconnector$coremodNightVisionAmount(LivingEntity entity, float partialTick, Operation<Float> original) {
                        boolean counts = entity.hasEffect(net.minecraft.world.effect.MobEffects.NIGHT_VISION);
                        return counts ? original.call(entity, partialTick) : 0.0F;
                    }
                """, "import net.minecraft.world.effect.MobEffects;\n");
    }

    @Test
    public void skullProfile() throws IOException {
        fixture("SkullRenderCoremodHookMixin", "net.minecraft.client.renderer.blockentity.SkullBlockRenderer", """
                import com.mojang.authlib.GameProfile;
                import javax.annotation.Nullable;
                import net.minecraft.client.renderer.RenderType;
                import net.minecraft.world.item.component.ResolvableProfile;
                import net.minecraft.world.level.block.SkullBlock;
                import org.spongepowered.asm.mixin.injection.Inject;
                import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
                """, """
                    private static GameProfile pending;
                    @Inject(method = "getRenderType(Lnet/minecraft/world/level/block/SkullBlock$Type;Lnet/minecraft/world/item/component/ResolvableProfile;)Lnet/minecraft/client/renderer/RenderType;",
                            at = @At("RETURN"), require = 0)
                    private static void lc$rememberHead(SkullBlock.Type type, @Nullable ResolvableProfile profile, CallbackInfoReturnable<RenderType> cir) {
                        pending = profile != null ? profile.gameProfile() : null;
                    }
                """, """
                    private static GameProfile pending;
                    @Inject(method = "getRenderType(Lnet/minecraft/world/level/block/SkullBlock$Type;Lcom/mojang/authlib/GameProfile;)Lnet/minecraft/client/renderer/RenderType;",
                            at = @At("RETURN"), require = 0)
                    private static void lc$rememberHead(SkullBlock.Type type, @Nullable GameProfile profile, CallbackInfoReturnable<RenderType> cir) {
                        pending = profile != null ? profile : null;
                    }
                """, "import net.minecraft.world.item.component.ResolvableProfile;\n");
    }

    @Test
    public void doesNotApplyAnAdapterTwice() throws IOException {
        Set<String> matched = new HashSet<>();
        String once = rewrite(MIXIN, INPUT, matched);
        assertEquals(Set.of("mixin adapter " + MIXIN + "#legacyconnector$coremodCameraOffset"), matched);
        matched.clear();
        assertEquals(once, rewrite(MIXIN, once, matched));
        assertTrue(matched.isEmpty());
    }

    @Test
    public void runtimeConversionFailsWhenAnAdapterNoLongerMatches() throws IOException {
        Path rules = tmp.newFolder().toPath();
        for (String name : new String[]{"exclude.txt", "absent.txt"}) Files.createFile(rules.resolve(name));
        Files.writeString(rules.resolve(TABLE.getFileName()), Files.readString(TABLE)
                .replace("source ../../upstream/src/main/java", "source " + src));
        write(MIXIN, INPUT.replace("move(FFF)V", "move(FFD)V"));
        Path output = tmp.newFolder().toPath();
        Path overrides = tmp.newFolder().toPath();
        Path report = tmp.newFolder().toPath();
        IOException e = assertThrows(IOException.class, () -> SourceConverter.convert(src, rules, output, overrides, report, ""));
        assertTrue(e.getMessage().startsWith("Required Mixin adapters did not match upstream:"));
        assertTrue(e.getMessage().contains(MIXIN + "#legacyconnector$coremodCameraOffset"));
        assertFalse(Files.exists(output.resolve(MIXIN.replace('.', '/') + ".java")));
    }

    private void enchantLevelStub() throws IOException {
        stub(PACKAGE + "CoremodSitesWorld", """
                class CoremodSitesWorld {
                    static int enchantLevel(net.minecraft.core.Holder<net.minecraft.world.item.enchantment.Enchantment> enchantment,
                            Object entity, int level) { return level; }
                }
                """);
    }

    private void fixture(String mixin, String owner, String imports, String before, String after, String... removedImports) throws IOException {
        String prefix = "package " + PACKAGE.substring(0, PACKAGE.length() - 1) + ";\n" + imports + "import " + owner + ";\n"
                + "import org.spongepowered.asm.mixin.Mixin;\nimport " + AT + ";\n"
                + "@Mixin(" + owner.substring(owner.lastIndexOf('.') + 1) + ".class)\npublic abstract class " + mixin + " {\n";
        String expected = prefix + after + "}\n";
        for (String removed : removedImports) expected = expected.replace(removed, "");
        Set<String> matched = new HashSet<>();
        assertEquals(expected, rewrite(PACKAGE + mixin, prefix + before + "}\n", matched));
        assertEquals(1, matched.size());
        matched.clear();
        assertEquals(expected, rewrite(PACKAGE + mixin, expected, matched));
        assertTrue(matched.isEmpty());
    }

    private void untouched(String input) throws IOException {
        assertEquals(input, rewrite(MIXIN, input));
    }

    private void stub(String qualified, String declaration) throws IOException {
        write(qualified, "package " + qualified.substring(0, qualified.lastIndexOf('.')) + "; public " + declaration);
    }

    private Path write(String qualified, String input) throws IOException {
        Path file = src.resolve(qualified.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, input);
        return file;
    }

    private String rewrite(String qualified, String input) throws IOException {
        return rewrite(qualified, input, new HashSet<>());
    }

    private String rewrite(String qualified, String input, Set<String> matched) throws IOException {
        Path file = write(qualified, input);
        TypedRewriter pass = new TypedRewriter(new TypedRules(), adapters, name -> name, name -> false, name -> false);
        Path errors = src.resolve("errors.txt");
        Map<Path, String> changed = pass.rewrite(java.util.List.of(file), src, "", errors);
        assertEquals(Files.readString(errors), 0, pass.errors);
        matched.addAll(pass.applied.keySet());
        return changed.getOrDefault(file, input);
    }
}
