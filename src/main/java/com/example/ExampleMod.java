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

    private static final Set<String> SPECIAL_PLATES = ConcurrentHashMap.newKeySet();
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
            ServerWorld world = player.getServerWorld();Iterator<Map.Entry<UUID, StasisPearlData>> pearlIt = STASIS_PEARLS.entrySet().iterator();
        while (pearlIt.hasNext()) {
            Map.Entry<UUID, StasisPearlData> entry = pearlIt.next();
            UUID pearlId = entry.getKey();
            StasisPearlData data = entry.getValue();

            EnderPearlEntity pearl = findPearlEntity(server, pearlId);
            if (pearl == null || !pearl.isAlive()) {
                pearlIt.remove();
                continue;
            }

            if (data.launchedByCannon) {
                data.ticksLaunched++;
                ServerWorld pw = (ServerWorld) pearl.getWorld();
                List<LivingEntity> nearby = pw.getEntitiesByClass(
                    LivingEntity.class,
                    pearl.getBoundingBox().expand(10.0),
                    ent -> ent.isAlive() && !ent.getUuid().equals(data.casterUuid)
                );
                if (!nearby.isEmpty()) {
                    LivingEntity target = nearby.get(0);
                    Vec3d toTarget = target.getPos().add(0, target.getHeight() * 0.5, 0).subtract(pearl.getPos()).normalize();
                    Vec3d vel = pearl.getVelocity();
                    double speed = vel.length();
                    if (speed > 0.01) {
                        pearl.setVelocity(vel.normalize().multiply(0.82).add(toTarget.multiply(0.18)).normalize().multiply(speed));
                    }
                }
                if (data.ticksLaunched > 240) {
                    pearlIt.remove();
                }
            }
        }
    }
    }
    private boolean launchPearlCannon(ServerPlayerEntity player, ServerWorld world, ItemStack stack, Hand hand) {
        MinecraftServer server = world.getServer();
        Map<UUID, EnderPearlEntity> uniquePlayerPearls = getUniquePlayerWaterPearls(server);
        if (uniquePlayerPearls.isEmpty()) return false;

        List<EnderPearlEntity> pearlsToLaunch = new ArrayList<>(uniquePlayerPearls.values());
        int count = pearlsToLaunch.size();

        Vec3d look = player.getRotationVec(1.0f).normalize();
        Vec3d right = look.crossProduct(new Vec3d(0, 1, 0)).normalize();
        Vec3d shoulderBase = player.getPos().add(0, 1.75, 0).subtract(look.multiply(0.7)).add(right.multiply(0.45));

        double maxSpread = (count == 1) ? 0.0 : Math.min(1.4, 0.18 * (count - 1));

        for (int i = 0; i < count; i++) {
            EnderPearlEntity pearl = pearlsToLaunch.get(i);
            StasisPearlData oldData = STASIS_PEARLS.get(pearl.getUuid());
            UUID ownerId = (oldData != null) ? oldData.ownerUuid : null;

            double offset = (count == 1) ? 0.0 : (((double) i / (count - 1)) - 0.5) * 2.0 * maxSpread;
            Vec3d dir = look.add(right.multiply(offset)).add(0, 0.58, 0).normalize();

            if (pearl.getWorld() != world) {
                ServerPlayerEntity ownerPlayer = (ownerId != null) ? server.getPlayerManager().getPlayer(ownerId) : null;
                STASIS_PEARLS.remove(pearl.getUuid());
                pearl.discard();

                EnderPearlEntity newPearl = new EnderPearlEntity(world, ownerPlayer != null ? ownerPlayer : player, new ItemStack(Items.ENDER_PEARL));
                newPearl.refreshPositionAndAngles(shoulderBase.x, shoulderBase.y, shoulderBase.z, player.getYaw(), player.getPitch());
                newPearl.setVelocity(dir.multiply(1.45));
                world.spawnEntity(newPearl);

                StasisPearlData newData = new StasisPearlData(ownerId != null ? ownerId : player.getUuid());
                newData.launchedByCannon = true;
                newData.casterUuid = player.getUuid();
                STASIS_PEARLS.put(newPearl.getUuid(), newData);
            } else {
                if (oldData != null) {
                    oldData.launchedByCannon = true;
                    oldData.casterUuid = player.getUuid();
                }
                pearl.refreshPositionAndAngles(shoulderBase.x, shoulderBase.y, shoulderBase.z, player.getYaw(), player.getPitch());
                pearl.setVelocity(dir.multiply(1.45));
            }
        }

        world.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.ENTITY_ITEM_BREAK, SoundCategory.PLAYERS, 1.0f, 1.0f);
        stack.decrement(1);
        player.sendEquipmentBreakStatus(Items.FISHING_ROD, hand == Hand.MAIN_HAND ? EquipmentSlot.MAINHAND : EquipmentSlot.OFFHAND);
        return true;
    }

    private Map<UUID, EnderPearlEntity> getUniquePlayerWaterPearls(MinecraftServer server) {
        Map<UUID, EnderPearlEntity> unique = new LinkedHashMap<>();
        Iterator<Map.Entry<UUID, StasisPearlData>> it = STASIS_PEARLS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, StasisPearlData> entry = it.next();
            StasisPearlData data = entry.getValue();
            if (data.launchedByCannon) continue;

            EnderPearlEntity pearl = findPearlEntity(server, entry.getKey());
            if (pearl == null || !pearl.isAlive()) {
                it.remove();
                continue;
            }
            if (pearl.isTouchingWater()) {
                if (!unique.containsKey(data.ownerUuid)) {
                    unique.put(data.ownerUuid, pearl);
                } else {
                    pearl.discard();
                    it.remove();
                }
            }
        }
        return unique;
    }

    private EnderPearlEntity findPearlEntity(MinecraftServer server, UUID uuid) {
        for (ServerWorld w : server.getWorlds()) {
            Entity e = w.getEntity(uuid);
            if (e instanceof EnderPearlEntity ep) return ep;
        }
        return null;
    }

    private boolean isValidAwakenedRod(ItemStack stack) {
        if (!stack.isOf(Items.FISHING_ROD) || stack.hasEnchantments()) return false;
        if (stack.getMaxDamage() - stack.getDamage() != 1) return false;
        NbtComponent comp = stack.get(DataComponentTypes.CUSTOM_DATA);
        if (comp == null) return false;
        NbtCompound nbt = comp.copyNbt();
        return nbt.getBoolean("awakened_rod").orElse(false) && nbt.getInt("ritual_step").orElse(0) == 4;
    }

    private BlockPos findNearbyPortal(World world, BlockPos center, int radius) {
        for (BlockPos bp : BlockPos.iterate(center.add(-radius, -radius, -radius), center.add(radius, radius, radius))) {
            if (world.getBlockState(bp).isOf(Blocks.NETHER_PORTAL)) {
                return bp.toImmutable();
            }
        }
        return null;
    }

    private boolean hasTag(ItemStack stack, String key) {
        NbtComponent comp = stack.get(DataComponentTypes.CUSTOM_DATA);
        return comp != null && comp.copyNbt().getBoolean(key).orElse(false);
    }

    private NbtCompound getOrCreateNbt(ItemStack stack) {
        NbtComponent comp = stack.get(DataComponentTypes.CUSTOM_DATA);
        return comp != null ? comp.copyNbt() : new NbtCompound();
    }
private String ensureRodId(ItemStack stack) {
        NbtCompound nbt = getOrCreateNbt(stack);
        String id = nbt.getString("rod_uuid").orElse("");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            nbt.putString("rod_uuid", id);
            stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
        }
        return id;
    }

    private void setRodStep(ItemStack stack, int step) {
        NbtCompound nbt = getOrCreateNbt(stack);
        nbt.putInt("ritual_step", step);
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
    }

    private ItemStack findRodById(ServerPlayerEntity player, String rodId) {
        for (int i = 0; i < player.getInventory().size(); i++) {
            ItemStack st = player.getInventory().getStack(i);
            if (st.isOf(Items.FISHING_ROD)) {
                NbtComponent comp = st.get(DataComponentTypes.CUSTOM_DATA);
                if (comp != null && rodId.equals(comp.copyNbt().getString("rod_uuid").orElse(""))) {
                    return st;
                }
            }
        }
        return null;
    }

    private String posKey(RegistryKey<World> dim, BlockPos pos) {
        return dim.getValue().toString() + ":" + pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    private BlockPos parsePos(String key) {
        try {
            String coords = key.split(":")[2];
            String[] parts = coords.split(",");
            return new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (Exception e) {
            return null;
        }
    }
}
