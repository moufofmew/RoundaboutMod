package net.hydra.jojomod.event;

import net.hydra.jojomod.access.IPlayerEntity;
import net.hydra.jojomod.entity.stand.StandEntity;
import net.hydra.jojomod.event.powers.StandUser;
import net.hydra.jojomod.util.MainUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.Clearable;
import net.minecraft.world.Container;
import net.minecraft.world.Containers;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.npc.InventoryCarrier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.stream.IntStream;

public class SavedArea {

    private record Loose(Entity entity, CompoundTag tag) {}
    private record Stock(Entity owner, List<ItemStack> stacks) {}

    private static final Set<SavedArea> ACTIVE = Collections.newSetFromMap(new WeakHashMap<>());
    private static final int MAX_BLOCK_ENTITY_RANGE = 256;
    private static final int[] ENTITY_SLOTS = IntStream.concat(IntStream.of(0, 400, 401), IntStream.range(500, 515)).toArray();

    private final ServerLevel level;
    private final AABB area;
    private final Map<UUID, Loose> loose = new HashMap<>();
    private final Map<UUID, Stock> stocks = new HashMap<>();
    private final Map<BlockPos, BlockState> blocks = new HashMap<>();
    private final Map<BlockPos, CompoundTag> blockEntities = new HashMap<>();
    private final Set<UUID> born = new HashSet<>();

    public SavedArea(ServerLevel level, Vec3 center, double range) {
        this.level = level;
        area = AABB.ofSize(center, range * 2, range * 2, range * 2);

        for (ServerPlayer player : level.players()) {
            if (area.intersects(player.getBoundingBox())) { closeMenu(player); }
        }

        for (Entity entity : level.getEntities((Entity) null, area)) {
            if (!entity.isAlive() || entity instanceof StandEntity) { continue; }
            if (isLoose(entity)) {
                loose.put(entity.getUUID(), new Loose(entity, tagOf(entity)));
            }
            List<ItemStack> stacks = new ArrayList<>();
            for (SlotAccess slot : slotsOf(entity, false)) { stacks.add(slot.get().copy()); }
            if (!stacks.isEmpty()) { stocks.put(entity.getUUID(), new Stock(entity, stacks)); }
        }

        AABB scan = area.intersect(AABB.ofSize(center, MAX_BLOCK_ENTITY_RANGE * 2, MAX_BLOCK_ENTITY_RANGE * 2, MAX_BLOCK_ENTITY_RANGE * 2));
        ChunkPos.rangeClosed(new ChunkPos(Mth.floor(scan.minX) >> 4, Mth.floor(scan.minZ) >> 4),
                new ChunkPos(Mth.floor(scan.maxX) >> 4, Mth.floor(scan.maxZ) >> 4)).forEach(pos -> {
            LevelChunk chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
            if (chunk != null) { chunk.getBlockEntities().values().forEach(this::saveBlockEntity); }
        });
        ACTIVE.add(this);
    }

    public void close() { ACTIVE.remove(this); }

    public static void onBlockChange(LevelChunk chunk, BlockPos pos, BlockState state) {
        if (chunk.getLevel().isClientSide() || ACTIVE.isEmpty()) { return; }
        BlockState old = chunk.getBlockState(pos);
        if (old == state) { return; }
        for (SavedArea saved : ACTIVE) {
            if (saved.level != chunk.getLevel() || !saved.contains(pos) || saved.blocks.containsKey(pos)) { continue; }
            BlockEntity entity = chunk.getBlockEntities().get(pos);
            saved.blocks.put(pos.immutable(), entity instanceof PistonMovingBlockEntity piston ? piston.getMovedState() : old);
            if (entity != null) { saved.saveBlockEntity(entity); }
        }
    }

    public static void onSpawn(ServerLevel level, Entity entity) {
        if (ACTIVE.isEmpty() || !isLoose(entity)) { return; }
        Entity owner = entity instanceof TraceableEntity traceable ? traceable.getOwner() : null;
        for (SavedArea saved : ACTIVE) {
            if (saved.level == level && saved.area.contains(entity.position()) && level.players().stream().noneMatch(player ->
                    !saved.stocks.containsKey(player.getUUID())
                            && (player == owner || player.isDeadOrDying() && player.deathTime == 0 && player.distanceToSqr(entity) < 9))) {
                saved.born.add(entity.getUUID());
            }
        }
    }

    private boolean contains(BlockPos pos) { return area.contains(Vec3.atCenterOf(pos)); }

    private void saveBlockEntity(BlockEntity entity) {
        if (contains(entity.getBlockPos()) && !(entity instanceof BeehiveBlockEntity)
                && !(entity instanceof PistonMovingBlockEntity)) {
            blockEntities.putIfAbsent(entity.getBlockPos().immutable(), entity.saveWithFullMetadata());
        }
    }

    public static CompoundTag tagOf(Entity entity) {
        CompoundTag tag = entity.saveWithoutId(new CompoundTag());
        tag.putString("id", EntityType.getKey(entity.getType()).toString());
        tag.remove("Passengers");
        return tag;
    }

    public void rewind(LivingEntity rewinder, Entity host) {
        for (ServerPlayer player : level.getServer().getPlayerList().getPlayers()) {
            if (stocks.containsKey(player.getUUID())) { closeMenu(player); }
        }
        rewindBlocks();
        rewindBlockEntities();
        rewindBlocks();
        close();
        rewindLoose();
        for (Stock stock : stocks.values()) { rewindStock(stock, rewinder, host); }
    }

    private void rewindLoose() {
        for (UUID uuid : born) {
            Entity entity = level.getEntity(uuid);
            if (entity != null) { entity.discard(); }
        }

        loose.forEach((uuid, saved) -> {
            Entity now = level.getEntity(uuid);
            if (now instanceof ItemEntity item) {
                item.setItem(ItemStack.of(saved.tag.getCompound("Item")));
            } else if (now == null && isDestroyed(saved.entity)) {
                EntityType.create(saved.tag, level).ifPresent(entity -> {
                    entity.setId(saved.entity.getId());
                    level.addFreshEntity(entity);
                });
            }
        });
    }

    private void rewindBlocks() {
        for (BlockPos pos : List.copyOf(blocks.keySet())) {
            level.setBlock(pos, blocks.get(pos), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
        }
    }

    private void rewindBlockEntities() {
        blockEntities.forEach((pos, tag) -> {
            BlockEntity entity = level.getBlockEntity(pos);
            if (entity == null || !tag.getString("id").equals(String.valueOf(BlockEntityType.getKey(entity.getType())))
                    || entity.saveWithFullMetadata().equals(tag)) { return; }
            Clearable.tryClear(entity);
            entity.load(tag);
            entity.setChanged();
            level.sendBlockUpdated(pos, entity.getBlockState(), entity.getBlockState(), Block.UPDATE_CLIENTS);
        });
    }

    private void rewindStock(Stock stock, LivingEntity rewinder, Entity host) {
        Entity owner = stock.owner;
        Entity now = owner instanceof Player
                ? level.getServer().getPlayerList().getPlayer(owner.getUUID()) : level.getEntity(owner.getUUID());
        if (now == null) {
            if (owner instanceof Player || !isDestroyed(owner)) { return; }
            now = owner;
        }
        if (now instanceof Player && now.isAlive() && !MainUtil.canRewindInTime(now, rewinder)) { return; }

        boolean dead = now != host && !now.isAlive()
                && !(now instanceof Player && level.getGameRules().getBoolean(GameRules.RULE_KEEPINVENTORY));
        List<SlotAccess> slots = slotsOf(now, dead);
        List<ItemStack> stacks = stock.stacks;
        for (int i = 0; i < slots.size(); i++) {
            ItemStack stack = i < stacks.size() ? stacks.get(i) : ItemStack.EMPTY;
            if (!ItemStack.matches(slots.get(i).get(), stack)) { slots.get(i).set(stack.copy()); }
        }
        for (int i = slots.size(); i < stacks.size(); i++) {
            Containers.dropItemStack(now.level(), now.getX(), now.getY(), now.getZ(), stacks.get(i).copy());
        }
    }

    private static List<SlotAccess> slotsOf(Entity entity, boolean dead) {
        List<SlotAccess> slots = new ArrayList<>();
        if (entity instanceof Player player) {
            addSlots(slots, player.getEnderChestInventory());
            addSlots(slots, ((IPlayerEntity) player).roundabout$getMaskInventory());
            addSlots(slots, ((IPlayerEntity) player).roundabout$getBlckSabbathPlayerInventory());
            if (!dead) { addSlots(slots, player.getInventory()); }
        }
        if (dead) { return slots; }

        if (entity instanceof LivingEntity living) {
            if (!(entity instanceof Player)) {
                for (EquipmentSlot slot : EquipmentSlot.values()) { slots.add(SlotAccess.forEquipmentSlot(living, slot)); }
            }
            if (entity instanceof InventoryCarrier carrier) { addSlots(slots, carrier.getInventory()); }
        } else if (entity instanceof Container container
                && !(entity instanceof ContainerEntity vehicle && vehicle.getLootTable() != null)) {
            addSlots(slots, container);
        }
        if (!(entity instanceof Player)) {
            for (int i : ENTITY_SLOTS) {
                SlotAccess slot = entity.getSlot(i);
                if (slot != SlotAccess.NULL) { slots.add(slot); }
            }
        }
        StandEntity stand = entity instanceof LivingEntity living ? ((StandUser) living).roundabout$getStand() : null;
        if (stand != null) {
            slots.add(new SlotAccess() {
                @Override public ItemStack get() { return stand.getHeldItem(); }
                @Override public boolean set(ItemStack stack) { stand.setHeldItem(stack); return true; }
            });
        }
        return slots;
    }

    private static void addSlots(List<SlotAccess> slots, Container container) {
        for (int i = 0; i < container.getContainerSize(); i++) { slots.add(SlotAccess.forContainer(container, i)); }
    }

    private static void closeMenu(ServerPlayer player) {
        if (player.containerMenu == player.inventoryMenu) { player.doCloseContainer(); } else { player.closeContainer(); }
    }

    private static boolean isLoose(Entity entity) {
        return entity.getType() == EntityType.ITEM || entity instanceof AbstractArrow || entity instanceof Boat
                || entity instanceof AbstractMinecart || entity instanceof ArmorStand || entity instanceof EndCrystal
                || entity instanceof FallingBlockEntity || entity instanceof PrimedTnt
                || entity instanceof HangingEntity && !(entity instanceof LeashFenceKnotEntity);
    }

    private static boolean isDestroyed(Entity entity) {
        return entity.getRemovalReason() != null && entity.getRemovalReason().shouldDestroy();
    }
}
