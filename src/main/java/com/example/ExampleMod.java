package com.example;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.projectile.FishingBobberEntity;
import net.minecraft.entity.projectile.thrown.EnderPearlEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
public class ExampleMod implements ModInitializer {
private static final Set SPECIAL_PLATES = ConcurrentHashMap.newKeySet();
private static final Map<UUID, RitualData> ACTIVE_RITUALS = new ConcurrentHashMap<>();
private static final Map<UUID, StasisPearlData> STASIS_PEARLS = new ConcurrentHashMap<>();
private static class RitualData {
String rodId;
BlockPos portalPos;
int step;
RitualData(String rodId, BlockPos portalPos, int step) {
this.rodId = rodId;
this.portalPos = portalPos;
this.step = step;
}
}
private static class StasisPearlData {
UUID ownerUuid;
UUID casterUuid;
boolean launchedByCannon;
int ticksLaunched;
StasisPearlData(UUID ownerUuid) {
this.ownerUuid = ownerUuid;
this.launchedByCannon = false;
}
}
@Override
public void onInitialize() {
registerCommands();
registerEvents();
}
private void registerCommands() {
CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
dispatcher.register(CommandManager.literal("giveplate")
.executes(ctx -> {
ServerPlayerEntity player = ctx.getSource().getPlayer();
if (player != null) {
ItemStack plate = new ItemStack(Items.OAK_PRESSURE_PLATE);
NbtCompound nbt = new NbtCompound();
nbt.putBoolean("special_plate", true);
plate.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
player.getInventory().insertStack(plate);
}
return 1;
}));
dispatcher.register(CommandManager.literal("givepearl")
.executes(ctx -> {
ServerPlayerEntity player = ctx.getSource().getPlayer();
if (player != null) {
ItemStack pearl = new ItemStack(Items.ENDER_PEARL);
NbtCompound nbt = new NbtCompound();
nbt.putBoolean("stasis_pearl", true);
pearl.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
player.getInventory().insertStack(pearl);
}
return 1;
}));
});
}
private void registerEvents() {
UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
if (world.isClient()) return ActionResult.PASS;
ItemStack stack = player.getStackInHand(hand);
BlockPos placedPos = hitResult.getBlockPos().offset(hitResult.getSide());
if (stack.isOf(Items.OAK_PRESSURE_PLATE) && hasTag(stack, "special_plate")) {
BlockPos portalPos = findNearbyPortal(world, placedPos, 10);
if (portalPos != null) {
SPECIAL_PLATES.add(posKey(world.getRegistryKey(), placedPos));
}
}
return ActionResult.PASS;
});
PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
if (world.isClient()) return;
SPECIAL_PLATES.remove(posKey(world.getRegistryKey(), pos));
});
UseItemCallback.EVENT.register((player, world, hand) -> {
if (world.isClient() || !(player instanceof ServerPlayerEntity serverPlayer)) {
return ActionResult.PASS;
}
ItemStack stack = player.getStackInHand(hand);
if (stack.isOf(Items.ENDER_PEARL) && !stack.hasEnchantments() && hasTag(stack, "stasis_pearl")) {
ServerWorld sw = (ServerWorld) world;
EnderPearlEntity pearl = new EnderPearlEntity(sw, serverPlayer, stack);
pearl.setVelocity(serverPlayer, serverPlayer.getPitch(), serverPlayer.getYaw(), 0.0F, 1.5F, 1.0F);
sw.spawnEntity(pearl);
STASIS_PEARLS.put(pearl.getUuid(), new StasisPearlData(serverPlayer.getUuid()));
if (!serverPlayer.isCreative()) {
stack.decrement(1);
}
return ActionResult.SUCCESS;
}
if (stack.isOf(Items.FISHING_ROD) && isValidAwakenedRod(stack)) {
String mode = stack.getName().getString().trim();
if ("automatic pearl cannon".equals(mode)) {
boolean ok = launchPearlCannon(serverPlayer, (ServerWorld) world, stack, hand);
return ok ? ActionResult.SUCCESS : ActionResult.FAIL;
}
return ActionResult.FAIL;
}
return ActionResult.PASS;
});
ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
}
private void onServerTick(MinecraftServer server) {
for (ServerWorld world : server.getWorlds()) {
String dimPrefix = world.getRegistryKey().getValue().toString() + ":";
SPECIAL_PLATES.removeIf(key -> {
if (!key.startsWith(dimPrefix)) return false;
BlockPos p = parsePos(key);
return p != null && !world.getBlockState(p).isOf(Blocks.OAK_PRESSURE_PLATE);
});
}
for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
ServerWorld world = player.getServerWorld();
ItemStack mainHand = player.getMainHandStack();
RitualData ritual = ACTIVE_RITUALS.get(player.getUuid());
if (player.fishHook != null && mainHand.isOf(Items.FISHING_ROD) && !mainHand.hasEnchantments()
&& !hasTag(mainHand, "awakened_rod") && mainHand.get(DataComponentTypes.CUSTOM_NAME) == null) {
FishingBobberEntity hook = player.fishHook;
BlockPos p1 = hook.getBlockPos();
BlockPos p2 = p1.down();
BlockPos platePos = SPECIAL_PLATES.contains(posKey(world.getRegistryKey(), p1)) ? p1
: (SPECIAL_PLATES.contains(posKey(world.getRegistryKey(), p2)) ? p2 : null);
if (platePos != null && world.getRegistryKey() == World.OVERWORLD) {
BlockPos portalPos = findNearbyPortal(world, platePos, 10);
if (portalPos != null) {
String rodId = ensureRodId(mainHand);
setRodStep(mainHand, 2);
ACTIVE_RITUALS.put(player.getUuid(), new RitualData(rodId, portalPos, 2));
}
}
}
if (ritual != null) {
ItemStack rod = findRodById(player, ritual.rodId);
if (rod == null || rod.hasEnchantments()) {
ACTIVE_RITUALS.remove(player.getUuid());
} else if (ritual.step == 2 && world.getRegistryKey() == World.NETHER) {
ritual.step = 3;
setRodStep(rod, 3);
} else if (ritual.step == 3 && world.getRegistryKey() == World.OVERWORLD) {
if (player.getBlockPos().isWithinDistance(ritual.portalPos, 12.0)) {
NbtCompound nbt = getOrCreateNbt(rod);
nbt.putBoolean("awakened_rod", true);
nbt.putInt("ritual_step", 4);
rod.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
rod.setDamage(rod.getMaxDam
